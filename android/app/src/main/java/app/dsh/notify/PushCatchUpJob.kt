package app.dsh.notify

import android.app.job.JobParameters
import android.app.job.JobService
import android.util.Log
import kotlin.concurrent.thread

/** Periodic catch-up fetch: covers notifications missed while the app process was killed. */
class PushCatchUpJob : JobService() {

    override fun onStartJob(params: JobParameters?): Boolean {
        val base = Settings(this).baseUrl
        if (base == null) {
            jobFinished(params, false)
            return false
        }
        thread(name = "dsh-push-catchup") {
            val delivered = try {
                DshPushClient.poll(this, base, Settings(this).pushKey)
            } catch (error: Exception) {
                Log.w(Notifier.TAG, "PUSH catch-up failed", error)
                0
            }
            Log.i(Notifier.TAG, "PUSH catch-up delivered=$delivered")
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}
