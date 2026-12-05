package app.morphe.extension.shared.updater;

import android.app.job.JobParameters;
import android.app.job.JobService;

/**
 * Background silent-download worker for the in-app updater.
 *
 * <p>The system runs this service on the periodic schedule enqueued by
 * {@link GitHubReleaseChecker#scheduleBackgroundUpdateCheck} (every 6 hours,
 * any network, persisted across reboot). It only checks the release API and
 * silently downloads + verifies the update into the app's private cache
 * dir — it never shows UI. When the user next opens the app, the onCreate
 * check finds the already-verified file and shows the "Install Update"
 * popup instantly, with zero wait. If the app happens to be open when a
 * background download finishes, the popup is shown from the live Activity
 * instead.</p>
 *
 * <p>The service reports completion via {@code jobFinished} only after the
 * check (and any download it started) is done, so the system does not kill
 * the download mid-flight. If the system stops the job early
 * ({@link #onStopJob}), it is rescheduled; the download itself is
 * resumable, so the next run continues it instead of restarting.</p>
 *
 * <p>No new permission is needed to run this service beyond
 * RECEIVE_BOOT_COMPLETED (for the persisted schedule), which the
 * update-checker resource patch adds to the manifest together with this
 * service declaration.</p>
 */
public class UpdateCheckJobService extends JobService {

    @Override
    public boolean onStartJob(final JobParameters params) {
        GitHubReleaseChecker.checkUpdateInBackground(getApplicationContext(), new Runnable() {
            @Override
            public void run() {
                jobFinished(params, false);
            }
        });
        // Work continues on the updater's own thread; jobFinished is called
        // when the check (and any download it started) is done.
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        // Constraints lost or system stopping us: reschedule so the check
        // (and the resumable download) is retried on the next window.
        return true;
    }
}
