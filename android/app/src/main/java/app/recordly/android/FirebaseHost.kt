package app.recordly.android

import android.content.Context
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.analytics.FirebaseAnalytics
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import org.json.JSONObject

/**
 * Firebase bootstrap for Android.
 *
 * The app is initialized manually from the public client identifiers in
 * BuildConfig (sourced from the ignored `android/local.properties`), so no
 * `google-services.json` or Gradle plugin is required. Debug and release
 * register separate Firebase Android apps in the same project (the debug
 * build type overrides FIREBASE_APPLICATION_ID; see build.gradle.kts).
 * Blank config means Firebase is disabled:
 * every entry point here returns null and callers fall back gracefully —
 * account sign-in becomes unavailable-now and analytics events drop, which
 * is exactly the state of builds without a Firebase project linked.
 *
 * Sessions live in Firebase Auth's on-device store. That is deliberate: the
 * renderer is served from a loopback port that changes per launch, so a
 * web-SDK session keyed by origin could never survive a restart.
 */
object FirebaseHost {
    private const val TAG = "FirebaseHost"

    @Volatile
    private var app: FirebaseApp? = null

    @Volatile
    private var initFailed = false
    private val lock = Any()

    val configured: Boolean
        get() = BuildConfig.FIREBASE_API_KEY.isNotBlank() &&
            BuildConfig.FIREBASE_APPLICATION_ID.isNotBlank() &&
            BuildConfig.FIREBASE_PROJECT_ID.isNotBlank()

    /** The Web OAuth client whose audience the ID token is minted for. */
    val webClientId: String
        get() = BuildConfig.GOOGLE_WEB_CLIENT_ID

    /** True only when everything the picker + verifier need is present. */
    val signInReady: Boolean
        get() = configured && webClientId.isNotBlank()

    fun ensure(context: Context): FirebaseApp? {
        app?.let { return it }
        // BuildConfig is static for the process, so a failed init will not
        // succeed on a retry: fail fast instead of re-logging on every call.
        if (initFailed) return null
        if (!configured) return null
        synchronized(lock) {
            app?.let { return it }
            if (initFailed) return null
            val existing = FirebaseApp.getApps(context).firstOrNull()
            if (existing != null) {
                app = existing
                return existing
            }
            return try {
                val created = FirebaseApp.initializeApp(
                    context.applicationContext,
                    FirebaseOptions.Builder()
                        .setApiKey(BuildConfig.FIREBASE_API_KEY)
                        .setApplicationId(BuildConfig.FIREBASE_APPLICATION_ID)
                        .setProjectId(BuildConfig.FIREBASE_PROJECT_ID)
                        .build(),
                )
                app = created
                created
            } catch (error: Throwable) {
                initFailed = true
                Log.w(TAG, "Firebase init failed; continuing unconfigured", error)
                null
            }
        }
    }

    fun auth(context: Context): FirebaseAuth? =
        ensure(context)?.let { FirebaseAuth.getInstance(it) }

    fun analytics(context: Context): FirebaseAnalytics? {
        ensure(context) ?: return null
        return FirebaseAnalytics.getInstance(context.applicationContext)
    }

    fun configJson(): JSONObject =
        JSONObject()
            .put("configured", signInReady)
            .put("analyticsConfigured", configured)

    fun userJson(user: FirebaseUser): JSONObject = JSONObject()
        .put("uid", user.uid)
        .put("email", user.email ?: JSONObject.NULL)
        .put("displayName", user.displayName ?: JSONObject.NULL)
        .put("photoUrl", user.photoUrl?.toString() ?: JSONObject.NULL)
}
