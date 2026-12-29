package com.financier.app

import android.app.Activity
import android.app.Application
import android.content.ComponentCallbacks2
import android.os.Bundle
import com.financier.app.common.ScreenPerfTracker
import com.financier.app.common.SessionManager
import java.util.concurrent.atomic.AtomicInteger

/**
 * Application subclass managing process-level foreground/background tracking so deferred
 * session activity timestamps flush cleanly when the app moves to the background.
 */
class FinancierApp : Application() {

    private val startedActivities = AtomicInteger(0)

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) {
                startedActivities.incrementAndGet()
            }
            override fun onActivityResumed(activity: Activity) {
                ScreenPerfTracker.onActivityResumed(activity)
            }
            override fun onActivityPaused(activity: Activity) {
                ScreenPerfTracker.onActivityPaused(activity)
            }
            override fun onActivityStopped(activity: Activity) {
                val remaining = startedActivities.decrementAndGet().coerceAtLeast(0)
                if (remaining == 0 && !activity.isChangingConfigurations) {
                    SessionManager.flushActivity(this@FinancierApp)
                }
            }
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) {
                ScreenPerfTracker.onActivityDestroyed(activity)
            }
        })
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            SessionManager.flushActivity(this)
        }
    }
}
