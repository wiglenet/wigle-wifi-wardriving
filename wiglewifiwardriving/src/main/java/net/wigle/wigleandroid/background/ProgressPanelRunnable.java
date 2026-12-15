package net.wigle.wigleandroid.background;

import static android.view.View.VISIBLE;

import android.os.Bundle;
import android.os.Message;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.fragment.app.FragmentActivity;

import net.wigle.wigleandroid.ProgressPanel;
import net.wigle.wigleandroid.R;
import net.wigle.wigleandroid.db.DbSemaphore;
import net.wigle.wigleandroid.ui.WiGLEToast;
import net.wigle.wigleandroid.util.Logging;

public abstract class ProgressPanelRunnable implements AlertSettable {
    protected ProgressPanel pp;
    protected final Object lock = new Object();
    protected final BackgroundGuiHandler handler;

    protected final UniqueTaskExecutorService executorService;
    protected final FragmentActivity activity;
    protected int lastSentPercent = -1;
    protected int lastTaskQueueDepth = -1;

    protected ProgressPanelRunnable(final FragmentActivity fragmentActivity, final UniqueTaskExecutorService executorService, final boolean showProgress) {
        this.executorService = executorService;
        this.activity = fragmentActivity;
        if (showProgress) activateProgressPanel(activity);
        this.handler = new BackgroundGuiHandler(activity, lock, pp, this);
    }
    protected void activateProgressPanel(final FragmentActivity context) {
        final LinearLayout progressLayout = context.findViewById(R.id.inline_status_bar);
        //ALIBI: test and avoid re-init if panel is already showing.
        if (null == progressLayout || VISIBLE != progressLayout.getVisibility()) {
            final TextView progressLabel = context.findViewById(R.id.inline_progress_status);
            final ProgressBar progressBar = context.findViewById(R.id.inline_status_progress);
            final TextView queueLabel = context.findViewById(R.id.inline_progress_queue_status);
            if ((null != progressLayout) && (null != progressLabel) && (null != progressBar)) {
                pp = new ProgressPanel(progressLayout, progressLabel, progressBar, queueLabel);
                pp.show();
                final Button taskCancelButton = context.findViewById(R.id.inline_status_cancel);
                taskCancelButton.setVisibility(View.GONE);
                //taskCancelButton.setOnClickListener(v -> {
                // TODO: make these subclasses cancellable, link to cancel button
                //  });
                //ALIBI: this will get replaced as soon as the progress is set for the first time
                progressBar.setIndeterminate(true);

                pp.setMessage(context.getString(R.string.status_working));
                pp.setIndeterminate();
            } else {
                Logging.warn("Progress panel is null");
            }
        }
    }

    @Override
    public final void clearProgressDialog() {
        if (null != pp && (executorService == null || executorService.getQueue().size() == 0) ) {
            pp.hide();
            pp = null;
        }
    }

    protected void onProgressUpdate(Integer percent) {
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                //DEBUG: Logging.info("progress: "+percent);
                if (null != pp) {
                    if (100 == percent) {
                        if (executorService == null || executorService.getQueue().size() == 0) {
                            pp.hide();
                        }
                        return;
                    }
                    if (percent > lastSentPercent) {
                        pp.setProgress(percent);
                        lastSentPercent = percent;
                    }
                    if (null != executorService) {
                        final int curSize = executorService.getQueue().size();
                        if (curSize != lastTaskQueueDepth) {
                            if (curSize == 0) {
                                pp.hideQueue();
                            } else {
                                pp.setQueue(activity.getString(R.string.queued_jobs, curSize));
                            }
                            lastTaskQueueDepth = curSize;
                        }
                    }
                }
            }
        });
    }

    protected void setProgressStatus(final int id) {
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (pp != null) {
                    pp.show();
                    pp.setMessage(activity.getString(id));
                } else {
                    Logging.error("Null panel on setProgressStatus");
                }
            }});
    }

    protected void reactivateProgressBar(final int id) {
        activity.runOnUiThread(() -> {
            if (null != pp) {
                pp.show();
                setProgressStatus(id);
                pp.setIndeterminate();
            }
        });
    }

    protected void setProgressIndeterminate() {
        if (null != pp) {
            pp.setIndeterminate();
        }
    }

    /**
     * @return a hold on the database work slot, which the caller must close; or null, after telling the
     * user, if another job has it
     */
    protected final DbSemaphore.Hold tryAcquireDb(final DbSemaphore.Kind kind) {
        final DbSemaphore.Hold hold = DbSemaphore.tryBegin(kind);
        if (hold == null) {
            Logging.info(getClass().getSimpleName() + ": refused, " + DbSemaphore.current() + " is running");
            activity.runOnUiThread(() -> {
                clearProgressDialog();
                WiGLEToast.showOverFragment(activity, R.string.error_general,
                        activity.getString(R.string.db_busy));
            });
        }
        return hold;
    }

    protected abstract void onPreExecute();
    protected abstract void onPostExecute(final String result);

    //TODO: do we ever need this?
    protected final void sendBundledMessage(final int what, final Bundle bundle) {
        final Message msg = new Message();
        msg.what = what;
        msg.setData(bundle);
        handler.sendMessage(msg);
    }
}
