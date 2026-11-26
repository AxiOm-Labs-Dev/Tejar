package org.telegram.messenger;

import android.os.SystemClock;

import com.telegram.vpncore.VpnConfigRepository;
import com.telegram.vpncore.VpnProxyManager;

import org.telegram.tgnet.ConnectionsManager;
import org.telegram.ui.Components.ForegroundDetector;

/**
 * Tejar: without Background Connection the tunnel is paused when the app leaves the screen.
 * This keeps it up until outgoing messages, edits and uploads are done, and brings it back
 * for ones that start in the background (a reply from a notification, unsent messages resent
 * after the process restarted). Gives up after {@link #MAX_KEEP_MS} so a message that can
 * never be delivered does not hold the tunnel forever. All methods run on the UI thread.
 */
final class VpnOutgoingKeeper implements NotificationCenter.NotificationCenterDelegate {

    private static final long POLL_MS = 3_000;
    private static final long MAX_KEEP_MS = 10 * 60_000;

    private final VpnConfigRepository repo;
    private final VpnProxyManager manager;
    private final Runnable tick = this::tick;

    private boolean draining;
    private long drainStart;
    /** Set when MAX_KEEP_MS ran out; cleared in the foreground, so a stuck send cannot reopen the tunnel. */
    private boolean gaveUp;

    VpnOutgoingKeeper(VpnConfigRepository repo, VpnProxyManager manager) {
        this.repo = repo;
        this.manager = manager;
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            NotificationCenter.getInstance(a).addObserver(this, NotificationCenter.sendingMessagesChanged);
        }
    }

    void onForeground() {
        stopDrain();
        gaveUp = false;
    }

    /** Replaces the immediate pause: pauses now if nothing is pending, otherwise once it is sent. */
    void onBackground() {
        if (ApplicationLoader.isVpnBackgroundAllowed() || !manager.shouldPauseForEnergySaving()) return;
        startDrain();
        tick();
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id != NotificationCenter.sendingMessagesChanged || draining || gaveUp) return;
        if (!ForegroundDetector.getInstance().isBackground() || ApplicationLoader.isVpnBackgroundAllowed()) return;
        if (!repo.isVpnRunning() || repo.getActive() == null || !hasPendingOutgoing()) return;
        // Paused, or never started because the process was started in the background.
        if (!manager.shouldPauseForEnergySaving()) manager.resumeProxy();
        startDrain();
        AndroidUtilities.runOnUIThread(tick, POLL_MS);
    }

    private void startDrain() {
        AndroidUtilities.cancelRunOnUIThread(tick);
        draining = true;
        drainStart = SystemClock.elapsedRealtime();
    }

    private void stopDrain() {
        AndroidUtilities.cancelRunOnUIThread(tick);
        draining = false;
    }

    private void tick() {
        if (!draining) return;
        if (!ForegroundDetector.getInstance().isBackground() || ApplicationLoader.isVpnBackgroundAllowed()
                || !repo.isVpnRunning()) {
            stopDrain();
            return;
        }
        if (hasPendingOutgoing()) {
            if (SystemClock.elapsedRealtime() - drainStart < MAX_KEEP_MS) {
                wakeAccountsWithPending();
                AndroidUtilities.runOnUIThread(tick, POLL_MS);
                return;
            }
            gaveUp = true;
            FileLog.d("VpnOutgoingKeeper: outgoing still pending after " + MAX_KEEP_MS / 1000 + " s, pausing the tunnel");
        }
        stopDrain();
        if (manager.shouldPauseForEnergySaving()) {
            manager.pauseProxy();
        }
    }

    private static boolean hasPendingOutgoing() {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (hasPendingOutgoing(a)) return true;
        }
        return false;
    }

    private static boolean hasPendingOutgoing(int account) {
        return UserConfig.getInstance(account).isClientActivated()
                && (SendMessagesHelper.getInstance(account).hasPendingOutgoing()
                || FileLoader.getInstance(account).hasUploads());
    }

    /** tgnet suspends its connections ~10 s into the background unless a file transfer is running. */
    private static void wakeAccountsWithPending() {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (hasPendingOutgoing(a)) {
                ConnectionsManager.getInstance(a).resumeNetworkMaybe();
            }
        }
    }
}
