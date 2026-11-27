package fi.lorzweq.uutiskooste

import android.app.Activity
import android.app.Application
import android.os.Bundle

/**
 * Pyyhkii uutissivujen evästeet ja tallennukset aina, kun sovellus käynnistyy
 * ja kun käyttäjä poistuu sovelluksesta (yksikään näkymä ei ole enää näkyvissä).
 */
class App : Application() {

    private var started = 0

    override fun onCreate() {
        super.onCreate()
        Privacy.loadBlocklist(this)
        Privacy.wipe(this)

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                started++
            }

            override fun onActivityStopped(activity: Activity) {
                started--
                if (started <= 0 && !activity.isChangingConfigurations) {
                    started = 0
                    Privacy.wipe(this@App)
                }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }
}
