// SPDX-License-Identifier: GPL-2.0-or-later
package app.chameleon;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.PersistableBundle;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Clipboard sharing with the desktop (the "Clipboard sharing" setting; the
 * KWin shim's side is shim/core/clipboard.c). Text only, passed in pipes:
 * the desktop's copies arrive as CHAM_CLIPBOARD_DATA and go onto Android's
 * clipboard; Android's new text is announced with CHAM_CLIPBOARD_OFFER and
 * written into each CHAM_CLIPBOARD_REQUEST pipe when a desktop app pastes.
 * Android lets only the app in front read its clipboard, so new text is
 * looked for when this app gets the focus and while it has it.
 */
final class ClipboardShare implements ClipboardManager.OnPrimaryClipChangedListener {
    static {
        System.loadLibrary("chameleon_presenter");
    }

    private static final String TAG = "Chameleon";
    // common/chameleon_proto.h
    private static final int DATA = 6;
    private static final int REQUEST = 7;
    // Android's clipboard goes through Binder, which refuses much more.
    private static final int MAX_BYTES = 1 << 20;
    // A desktop app that stops writing mid-copy, or stops reading mid-paste,
    // must not stall this thread.
    private static final int TIMEOUT_MS = 5000;
    private static final int PIPE_BUF = 4096;
    // ClipDescription.EXTRA_IS_SENSITIVE, API 33; older Androids ignore it.
    private static final String EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE";

    private static native long nativeClipboardWait();
    private static native void nativeClipboardOffer(boolean secret);

    private static ClipboardShare sInstance;

    private final Context mContext;
    private final ClipboardManager mClipboard;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private volatile boolean mEnabled;
    // The text both sides have: Android's last offered text or the desktop's
    // last copy, so neither is sent back where it came from.
    private volatile String mText;
    // Android's clip last looked at; reading the clip itself makes Android 12+
    // show "pasted from your clipboard", so it is only read when it changed.
    private long mSeen = -1;

    static ClipboardShare get(Context context) {
        if (sInstance == null)
            sInstance = new ClipboardShare(context.getApplicationContext());
        return sInstance;
    }

    private ClipboardShare(Context context) {
        mContext = context;
        mClipboard = context.getSystemService(ClipboardManager.class);
        mClipboard.addPrimaryClipChangedListener(this);
        Thread thread = new Thread(this::serve, "chameleon-clipboard");
        thread.setDaemon(true);
        thread.start();
    }

    void setEnabled(boolean enabled) {
        mEnabled = enabled;
    }

    /** Main thread: Android's clipboard may have new text. */
    @Override
    public void onPrimaryClipChanged() {
        if (!mEnabled)
            return;
        ClipDescription description = mClipboard.getPrimaryClipDescription();
        if (description == null || description.getTimestamp() == mSeen)
            return;
        // Text only: coerceToText() turns an image or a file into its URI.
        if (!description.hasMimeType("text/*")) {
            mSeen = description.getTimestamp();
            return;
        }
        ClipData clip = mClipboard.getPrimaryClip(); // null without the focus
        if (clip == null || clip.getItemCount() == 0)
            return;
        mSeen = description.getTimestamp();
        CharSequence text = clip.getItemAt(0).coerceToText(mContext);
        if (text == null || text.length() == 0 || text.toString().equals(mText))
            return;
        mText = text.toString();
        PersistableBundle extras = description.getExtras();
        nativeClipboardOffer(extras != null && extras.getBoolean(EXTRA_IS_SENSITIVE));
    }

    private void serve() {
        for (;;) {
            long next = nativeClipboardWait();
            int type = (int) (next >>> 32) & 0xff;
            boolean secret = (next >>> 40 & 1) != 0;
            try (ParcelFileDescriptor pipe = ParcelFileDescriptor.adoptFd((int) next)) {
                if (!mEnabled)
                    continue;
                if (type == DATA)
                    receive(pipe, secret);
                else if (type == REQUEST)
                    send(pipe);
            } catch (IOException e) {
                Log.w(TAG, "clipboard: " + e);
            }
        }
    }

    /**
     * The desktop copied text: put it on Android's clipboard, marked
     * sensitive when a password manager copied it, so Android hides it.
     * The other way, sensitive Android text is a password to KDE too.
     */
    private void receive(ParcelFileDescriptor pipe, boolean secret) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] chunk = new byte[16384];
        StructPollfd readable = new StructPollfd();
        readable.fd = pipe.getFileDescriptor();
        readable.events = (short) OsConstants.POLLIN;
        try (FileInputStream in = new FileInputStream(pipe.getFileDescriptor())) {
            for (;;) {
                try {
                    if (Os.poll(new StructPollfd[] {readable}, TIMEOUT_MS) == 0) {
                        Log.w(TAG, "clipboard: the desktop app stopped sending its text; not copied to Android");
                        return;
                    }
                } catch (ErrnoException e) {
                    throw new IOException(e);
                }
                int n = in.read(chunk);
                if (n <= 0)
                    break;
                bytes.write(chunk, 0, n);
                if (bytes.size() > MAX_BYTES) {
                    Log.w(TAG, "clipboard: the desktop's text is over 1 MiB; not copied to Android");
                    return;
                }
            }
        }
        if (bytes.size() == 0)
            return;
        String text = new String(bytes.toByteArray(), StandardCharsets.UTF_8);
        mText = text;
        ClipData clip = ClipData.newPlainText("Chameleon", text);
        if (secret) {
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean(EXTRA_IS_SENSITIVE, true);
            clip.getDescription().setExtras(extras);
        }
        mMain.post(() -> {
            try {
                mClipboard.setPrimaryClip(clip);
            } catch (RuntimeException e) {
                Log.w(TAG, "clipboard: " + e);
            }
        });
    }

    /** A desktop app pastes Android's text. */
    private void send(ParcelFileDescriptor pipe) throws IOException {
        String text = mText;
        if (text == null)
            return;
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        StructPollfd writable = new StructPollfd();
        writable.fd = pipe.getFileDescriptor();
        writable.events = (short) OsConstants.POLLOUT;
        try {
            for (int done = 0; done < bytes.length;) {
                if (Os.poll(new StructPollfd[] {writable}, TIMEOUT_MS) == 0) {
                    Log.w(TAG, "clipboard: the desktop app stopped reading the text it pastes");
                    return;
                }
                // A pipe that polls writable has room for PIPE_BUF bytes, so
                // a write of at most that much never blocks (no O_NONBLOCK
                // needed: Os.fcntlInt is public only from Android 11).
                try {
                    done += Os.write(writable.fd, bytes, done,
                            Math.min(PIPE_BUF, bytes.length - done));
                } catch (ErrnoException e) {
                    if (e.errno != OsConstants.EAGAIN)
                        throw e;
                }
            }
        } catch (ErrnoException e) {
            throw new IOException(e);
        }
    }
}
