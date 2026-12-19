"""Measure camera travel in a 60 fps Clock export or a reference clip.

uv run --no-project --with opencv-python-headless --with numpy python dev/measure-zoom.py VIDEO [--clock REPORT]
"""
import argparse
import json
from pathlib import Path

import cv2
import numpy as np


def track(previous, current):
    # Estimate one shared transform. Key labels make good landmarks; the tap
    # indicator, changing digits, webcam and wallpaper should be outliers.
    points = cv2.goodFeaturesToTrack(previous, 500, 0.009, 6)
    if points is None or len(points) < 5:
        return None
    moved, status, error = cv2.calcOpticalFlowPyrLK(
        previous, current, points, None, winSize=(27, 27), maxLevel=3
    )
    keep = (status.ravel() == 1) & (error.ravel() < 35)
    if keep.sum() < 5:
        return None
    matrix, inliers = cv2.estimateAffinePartial2D(
        points[keep], moved[keep], method=cv2.RANSAC, ransacReprojThreshold=1.2
    )
    if matrix is None or inliers.mean() <= 0.4 or abs(matrix[0, 1]) >= 0.015:
        return None
    height, width = current.shape
    center = matrix @ np.array([width / 2, height / 2, 1])
    dx, dy = center / np.array([width, height]) - 0.5
    return float(matrix[0, 0]), dx, dy


def read_steps(path):
    video = cv2.VideoCapture(str(path))
    fps = video.get(cv2.CAP_PROP_FPS)
    if not video.isOpened() or abs(fps - 60) > 0.01:
        raise ValueError("Expected a readable 60 fps export")
    previous = None
    steps = []
    while True:
        ok, image = video.read()
        if not ok:
            break
        scale = min(1, 960 / max(image.shape[:2]))
        image = cv2.resize(image, None, fx=scale, fy=scale, interpolation=cv2.INTER_AREA)
        current = cv2.cvtColor(image, cv2.COLOR_BGR2GRAY)
        pose = (1.0, 0, 0) if previous is None else track(previous, current)
        steps.append(pose if pose is not None else (np.nan, np.nan, np.nan))
        previous = current
    video.release()
    return np.array(steps, dtype=float)


def measure_visit(steps, label, start, end):
    motion = steps[start:end + 1]
    if start < 0 or len(motion) < 2 or end >= len(steps):
        raise ValueError(f"Missing frames for {label}")
    lost = np.flatnonzero(~np.isfinite(motion).all(axis=1))
    if len(lost):
        frame = start + int(lost[0])
        raise ValueError(f"Lost visual tracking for {label} at frame {frame} ({frame / 60:.3f} s); "
                         "check that the screen remains visible during blur")
    samples = motion[:, 0]
    scales = np.cumprod(samples)
    peak = scales.max()
    if peak < 1.05:
        raise ValueError(f"No measurable zoom for {label}")
    progress = (scales - 1) / (peak - 1)
    low, high, settled = (np.flatnonzero(progress >= q) for q in (0.10, 0.90, 0.99))
    enter = high[0] - low[0]
    leave = low[-1] - high[-1]
    acceleration = np.abs(np.diff(samples)).max()
    print(f"{label}: peak {peak:.3f}x, 10-90% in/out {enter / .06:.0f}/{leave / .06:.0f} ms, "
          f">=10% {len(low) / .06:.0f} ms, >=90% {len(high) / .06:.0f} ms, "
          f">=99% {len(settled) / .06:.0f} ms, steps {samples.max()-1:+.2%}/{samples.min()-1:+.2%}, "
          f"max step change {acceleration:.2%}/frame, end {scales[-1]:.3f}x")
    return motion, scales, enter, leave, len(high), len(settled), acceleration


def check_clock(steps, report):
    if len(steps) != report["frames"]:
        raise ValueError("Clock report and video frame counts differ")
    regions = report["editor"]["zoomRegions"]
    if len(regions) != 4:
        raise ValueError("Use the standard four-key Clock fixture")
    # The fixture requests a connected keypad move, a pause, then two
    # isolated visits. Check the actual exported poses, not just block times.
    for run in (regions[:2], regions[2:3], regions[3:]):
        label = " -> ".join(region["id"] for region in run)
        start = int(np.ceil(run[0]["startMs"] * 0.06))
        end = int(np.ceil(run[-1]["endMs"] * 0.06))
        motion, scales, enter, leave, near, settled, accel = measure_visit(steps, label, start, end)
        samples = motion[:, 0]
        if not (1.47 <= scales.max() <= 1.53 and abs(scales[-1] - 1) < 0.025):
            raise ValueError(f"Unexpected camera jump, depth or return in {label}")
        if not (1.021 < samples.max() < 1.026 and .979 < samples.min() < .984 and accel < .008):
            raise ValueError(f"Unexpected peak speed or acceleration in {label}")
        if not (22 <= enter <= 27 and 22 <= leave <= 28):
            raise ValueError("Full-amplitude travel differs from reference")
        if len(run) == 1:
            if not (33 <= near <= 42 and 8 <= settled <= 19):
                raise ValueError("Unexpected settling time")
        else:
            # Use the whole 1 → 5 move, including the coast under the second
            # tap. Project onto the travel axis so tracking noise on the
            # stationary end frames does not count as forward motion.
            tap = round((run[1]["startMs"] + 250) * .06) - start
            window = slice(tap - 48, tap + 22)
            pan = motion[window, 1:]
            direction = pan.sum(axis=0)
            distance = np.linalg.norm(direction)
            largest = np.linalg.norm(pan, axis=1).max()
            # B3 liquid spring intentionally breathes 1.50x -> ~1.42x mid-pan;
            # 1.40 still catches an accidental drop toward wide.
            if scales[window].min() < 1.40 or distance < .15 or largest > .025:
                raise ValueError("Expected a continuous glide without a dip to wide")
            progress = pan.cumsum(axis=0) @ direction / distance**2
            coast = np.argmax(progress >= .99) - np.argmax(progress >= .90)
            at_tap = progress[tap - window.start]
            print(f"  pan displacement {distance:.2%}, largest step {largest:.2%}, "
                  f"90-99% {coast / .06:.0f} ms, {at_tap:.2%} at contact")
            # B3 spring is still settling at contact (~78-88% in unit tests);
            # the pre-B3 quintic parked >=97% framed there.
            if not (10 <= coast <= 18 and .75 <= at_tap < .90):
                raise ValueError("Expected the keypad pan to ease through contact")


def describe_moves(steps):
    # Reference composites contain scene changes and animation. Do not carry
    # absolute scale across them; report each visible movement separately.
    moving = np.flatnonzero(np.abs(steps - 1) > 0.002)
    for run in np.split(moving, np.flatnonzero(np.diff(moving) > 5) + 1):
        if len(run) < 5:
            continue
        segment = steps[run[0]:run[-1] + 1]
        if not np.isfinite(segment).all():
            print(f"{run[0] / 60:.3f} s: tracking interrupted")
            continue
        scales = np.cumprod(segment)
        if abs(scales[-1] - 1) < 0.05:
            continue
        travel = (scales - 1) / (scales[-1] - 1)
        frames = np.count_nonzero((travel > 0.1) & (travel < 0.9))
        print(f"{run[0] / 60:.3f}-{run[-1] / 60:.3f} s: {scales[-1]:.3f}x, "
              f"visible run only: 10-90% {frames / .06:.0f} ms, peak step {np.abs(segment - 1).max():.2%}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("video", type=Path)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--clock", type=Path, help="Matching verify-motion-export JSON report")
    mode.add_argument("--visit", action="append", type=float, nargs=2, metavar=("START", "END"),
                      help="Measure a full approach and release between two times in seconds; repeatable")
    args = parser.parse_args()
    cv2.setNumThreads(2)
    ratios = read_steps(args.video)
    print(f"Decoded {len(ratios)} frames; {np.count_nonzero(~np.isfinite(ratios[:, 0]))} untracked steps.")
    if args.clock:
        check_clock(ratios, json.loads(args.clock.read_text(encoding="utf-8")))
    elif args.visit:
        for start, end in args.visit:
            measure_visit(ratios, f"{start:g}-{end:g} s", round(start * 60), round(end * 60))
    else:
        describe_moves(ratios[:, 0])
