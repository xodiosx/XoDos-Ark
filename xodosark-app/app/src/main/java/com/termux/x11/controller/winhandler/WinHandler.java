package com.termux.x11.controller.winhandler;

import android.content.Context;
import android.content.res.AssetManager;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;

import com.termux.x11.MainActivity;
import com.termux.x11.controller.core.StringUtils;
import com.termux.x11.controller.inputcontrols.ControlsProfile;
import com.termux.x11.controller.inputcontrols.ExternalController;
import com.termux.x11.controller.inputcontrols.FakeInputWriter;
import com.termux.x11.controller.inputcontrols.GamepadState;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

public class WinHandler {
    private static final String TAG = "WinHandler";
    private static final short SERVER_PORT = 7947;
    private static final short CLIENT_PORT = 7946;
    public static final int NUM_GAMEPAD_SLOTS = 4;

    // Input type bitmask matching Winlator Cmod / Ludashi
    public static final byte FLAG_INPUT_TYPE_XINPUT = 0x04;
    public static final byte FLAG_INPUT_TYPE_DINPUT = 0x08;
    public static final byte FLAG_INPUT_TYPE_BOTH   = FLAG_INPUT_TYPE_XINPUT | FLAG_INPUT_TYPE_DINPUT; // 0x0C

    // Legacy constants kept for compatibility
    public static final byte DINPUT_MAPPER_TYPE_STANDARD = 0;
    public static final byte DINPUT_MAPPER_TYPE_XINPUT = 1;

    // Slot modes
    public static final int SLOT_MODE_AUTO     = 0;
    public static final int SLOT_MODE_SPECIFIC = 1;
    public static final int SLOT_MODE_DISABLED = 2;

    private DatagramSocket socket;
    private final ByteBuffer sendData = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer receiveData = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
    private final DatagramPacket sendPacket = new DatagramPacket(sendData.array(), 64);
    private final DatagramPacket receivePacket = new DatagramPacket(receiveData.array(), 64);
    private final ArrayDeque<Runnable> actions = new ArrayDeque<>();
    private boolean initReceived = false;
    private boolean running = false;
    private OnGetProcessInfoListener onGetProcessInfoListener;
    private InetAddress localhost;
    private byte dinputMapperType = DINPUT_MAPPER_TYPE_XINPUT;
    private byte inputTypeFlags = FLAG_INPUT_TYPE_XINPUT;
    private final MainActivity activity;
    private final List<Integer> gamepadClients = new CopyOnWriteArrayList<>();

    // Per-slot configuration (allows assigning the same gamepad to multiple slots)
    private final int[] slotModes = {
            SLOT_MODE_AUTO, SLOT_MODE_DISABLED, SLOT_MODE_DISABLED, SLOT_MODE_DISABLED
    };
    private final String[] slotDescriptors = new String[NUM_GAMEPAD_SLOTS];
    private final int[] slotDeviceIds = { -1, -1, -1, -1 };
    private final Map<Integer, ExternalController> activeControllers = new HashMap<>();

    private final FakeInputWriter[] fakeInputWriters = new FakeInputWriter[NUM_GAMEPAD_SLOTS];
    private final String fakeInputPath;
    private LocalServerSocket vibrationServer;
    private volatile boolean vibrationRunning = false;
        private static final int OSC_DEVICE_ID = -1;
    private int oscSlot = -1;
    

    public WinHandler(MainActivity activity) {
        this.activity = activity;
        this.fakeInputPath = resolveFakeInputDir().getAbsolutePath();
    }

    private File resolveFakeInputDir() {
        String envDir = System.getenv("FAKE_EVDEV_DIR");
        if (envDir != null && !envDir.isEmpty()) {
            return new File(envDir);
        }
        String prefix = System.getenv("PREFIX");
        if (prefix == null || prefix.isEmpty()) {
            prefix = "/data/data/app.xodos2/files/usr/";
        }
        return new File(prefix, "tmp/fake-input");
    }

    public String getFakeInputPath() {
        return fakeInputPath;
    }

    /* ============================================================
     * NATIVE LIB DEPLOYMENT (assets/libfakeinput.so -> $PREFIX/lib)
     * ============================================================ */
    private void deployNativeLib() {
        final String assetName = "wfm/usr/lib/libfakeinput.so";
        final String fileName = "libfakeinput.so";

        String prefix = System.getenv("PREFIX");
        String home = System.getenv("HOME");

        File destDir;
        if (prefix != null && !prefix.isEmpty()) {
            destDir = new File(prefix, "lib");
        } else if (home != null && !home.isEmpty()) {
            destDir = new File(home, "lib");
        } else {
            destDir = new File(activity.getFilesDir(), "lib");
        }

        if (!destDir.exists() && !destDir.mkdirs()) {
            Log.e(TAG, "Cannot create native lib dir: " + destDir);
            return;
        }

        File outFile = new File(destDir, fileName);
        AssetManager am = activity.getAssets();
        InputStream in = null;
        FileOutputStream out = null;
        try {
            in = am.open(assetName);
            out = new FileOutputStream(outFile);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.getFD().sync();
            outFile.setReadable(true, false);
            outFile.setExecutable(true, false);
            Log.i(TAG, "Deployed native lib: " + outFile.getAbsolutePath());
        } catch (IOException e) {
            Log.e(TAG, "Deploy native lib failed: " + e.getMessage());
        } finally {
            try { if (in != null) in.close(); } catch (IOException ignored) {}
            try { if (out != null) out.close(); } catch (IOException ignored) {}
        }
    }


    private boolean isSlotUsedByPhysical(int slot) {
        if (slot < 0 || slot >= NUM_GAMEPAD_SLOTS) return false;
        if (slotModes[slot] == SLOT_MODE_SPECIFIC) return true;
        if (slotModes[slot] == SLOT_MODE_AUTO) {
            return getFirstConnectedController() != null;
        }
        return false;
    }

    private int assignOscSlot() {
        if (oscSlot >= 0 && oscSlot < NUM_GAMEPAD_SLOTS && !isSlotUsedByPhysical(oscSlot)) {
            if (fakeInputWriters[oscSlot] == null) {
                fakeInputWriters[oscSlot] = new FakeInputWriter(fakeInputPath, oscSlot);
            }
            fakeInputWriters[oscSlot].open();
            return oscSlot;
        }
        // Release old oscSlot if a physical controller just claimed it
        if (oscSlot != -1) {
            releaseOscSlot();
        }
        // Pick first slot not actively used by a physical controller (even if physical mode is DISABLED)
        for (int slot = 0; slot < NUM_GAMEPAD_SLOTS; slot++) {
            if (!isSlotUsedByPhysical(slot)) {
                oscSlot = slot;
                if (fakeInputWriters[slot] == null) {
                    fakeInputWriters[slot] = new FakeInputWriter(fakeInputPath, slot);
                }
                fakeInputWriters[slot].open();
                Log.d(TAG, "Assigned Virtual OSC to dedicated slot " + slot);
                return slot;
            }
        }
        return -1;
    }

    private void releaseOscSlot() {
        if (oscSlot >= 0 && oscSlot < NUM_GAMEPAD_SLOTS) {
            int oldSlot = oscSlot;
            oscSlot = -1;
            if (!isSlotUsedByPhysical(oldSlot) && fakeInputWriters[oldSlot] != null) {
                fakeInputWriters[oldSlot].destroy();
                fakeInputWriters[oldSlot] = null;
            }
            Log.d(TAG, "Released Virtual OSC slot " + oldSlot);
        }
    }


    public void resetFakeInput() {
        for (int i = 0; i < NUM_GAMEPAD_SLOTS; i++) {
            if (fakeInputWriters[i] != null) {
                fakeInputWriters[i].reset();
            }
        }
    }





       public void setSlotConfiguration(int slot, int mode, String descriptor, int deviceId) {
        if (slot < 0 || slot >= NUM_GAMEPAD_SLOTS) return;
        slotModes[slot] = mode;
        slotDescriptors[slot] = descriptor;
        slotDeviceIds[slot] = deviceId;

        if (mode == SLOT_MODE_DISABLED) {
            // Only destroy the writer if Virtual OSC is not currently using this slot
            if (oscSlot != slot && fakeInputWriters[slot] != null) {
                fakeInputWriters[slot].destroy();
                fakeInputWriters[slot] = null;
            }
        } else {
            // If Virtual OSC was occupying this slot, move OSC to another free slot
            if (oscSlot == slot && isSlotUsedByPhysical(slot)) {
                releaseOscSlot();
            }
            if (fakeInputWriters[slot] == null) {
                fakeInputWriters[slot] = new FakeInputWriter(fakeInputPath, slot);
            }
            fakeInputWriters[slot].open();
        }
    }

    private void initFakeInputWriters() {
        for (int i = 0; i < NUM_GAMEPAD_SLOTS; i++) {
            if (slotModes[i] != SLOT_MODE_DISABLED) {
                if (fakeInputWriters[i] == null) {
                    fakeInputWriters[i] = new FakeInputWriter(fakeInputPath, i);
                }
                fakeInputWriters[i].open();
            }
        }
    }


    public void setControllerSelection(boolean disabled, String descriptor, int deviceId) {
        if (disabled) {
            for (int i = 0; i < NUM_GAMEPAD_SLOTS; i++) {
                setSlotConfiguration(i, SLOT_MODE_DISABLED, null, -1);
            }
        } else if (descriptor != null || deviceId != -1) {
            setSlotConfiguration(0, SLOT_MODE_SPECIFIC, descriptor, deviceId);
        } else {
            setSlotConfiguration(0, SLOT_MODE_AUTO, null, -1);
        }
    }

    public boolean isAnySlotEnabled() {
        for (int mode : slotModes) {
            if (mode != SLOT_MODE_DISABLED) return true;
        }
        return false;
    }

    public boolean isControllerRegistered(int deviceId) {
        for (int i = 0; i < NUM_GAMEPAD_SLOTS; i++) {
            if (slotModes[i] == SLOT_MODE_SPECIFIC && slotDeviceIds[i] == deviceId) return true;
            if (slotModes[i] == SLOT_MODE_AUTO) {
                ExternalController first = getFirstConnectedController();
                if (first != null && first.getDeviceId() == deviceId) return true;
            }
        }
        return false;
    }


        private void destroyFakeInputWriters() {
        oscSlot = -1;
        for (int i = 0; i < NUM_GAMEPAD_SLOTS; i++) {
            if (fakeInputWriters[i] != null) {
                fakeInputWriters[i].destroy();
                fakeInputWriters[i] = null;
            }
        }
    }


        private void writeToFakeInput(int slot, GamepadState state) {
        if (slot < 0 || slot >= NUM_GAMEPAD_SLOTS || state == null) return;
        // Allow writing if slot is enabled for physical OR assigned to Virtual OSC
        if (slotModes[slot] == SLOT_MODE_DISABLED && oscSlot != slot) return;
        if (fakeInputWriters[slot] == null) {
            fakeInputWriters[slot] = new FakeInputWriter(fakeInputPath, slot);
            fakeInputWriters[slot].open();
        }
        fakeInputWriters[slot].writeGamepadState(state);
    }
    
    

    private ExternalController getOrCreateController(int deviceId) {
        ExternalController c = activeControllers.get(deviceId);
        if (c == null || !c.isConnected()) {
            c = ExternalController.getController(deviceId);
            if (c != null) {
                activeControllers.put(deviceId, c);
            }
        }
        return c;
    }

    private ExternalController getFirstConnectedController() {
        for (int id : InputDevice.getDeviceIds()) {
            ExternalController c = getOrCreateController(id);
            if (c != null && c.isConnected()) return c;
        }
        return null;
    }

    private boolean slotMatchesDevice(int slot, int deviceId, String descriptor) {
        int mode = slotModes[slot];
        if (mode == SLOT_MODE_DISABLED) return false;
        if (mode == SLOT_MODE_AUTO) {
            ExternalController first = getFirstConnectedController();
            return first != null && first.getDeviceId() == deviceId;
        }
        if (mode == SLOT_MODE_SPECIFIC) {
            if (slotDescriptors[slot] != null && descriptor != null) {
                return slotDescriptors[slot].equals(descriptor);
            }
            return slotDeviceIds[slot] != -1 && slotDeviceIds[slot] == deviceId;
        }
        return false;
    }

    private void dispatchStateToMatchingSlots(int deviceId, String descriptor, GamepadState state) {
        for (int slot = 0; slot < NUM_GAMEPAD_SLOTS; slot++) {
            if (slotMatchesDevice(slot, deviceId, descriptor)) {
                writeToFakeInput(slot, state);
            }
        }
    }


    public boolean onGenericMotionEvent(MotionEvent event) {
        if (!isAnySlotEnabled()) return false;
        int deviceId = event.getDeviceId();
        ExternalController controller = getOrCreateController(deviceId);
        if (controller != null && controller.updateStateFromMotionEvent(event)) {
            dispatchStateToMatchingSlots(deviceId, controller.getId(), controller.state);
            return true;
        }
        return false;
    }

    public boolean onKeyEvent(KeyEvent event) {
        if (!isAnySlotEnabled() || event.getRepeatCount() != 0) return false;
        int deviceId = event.getDeviceId();
        ExternalController controller = getOrCreateController(deviceId);
        if (controller != null) {
            int action = event.getAction();
            if ((action == KeyEvent.ACTION_DOWN || action == KeyEvent.ACTION_UP)
                    && controller.updateStateFromKeyEvent(event)) {
                dispatchStateToMatchingSlots(deviceId, controller.getId(), controller.state);
                return true;
            }
        }
        return false;
    }

    private ControlsProfile getActiveProfile() {
        if (activity != null && activity.getInputControlsView() != null) {
            return activity.getInputControlsView().getProfile();
        }
        return null;
    }

    public void sendGamepadState() {
        final ControlsProfile profile = getActiveProfile();
        final boolean useVirtualGamepad = profile != null
                && profile.isVirtualGamepad()
                && activity.getInputControlsView() != null;
               // && activity.getInputControlsView().isShowTouchscreenControls();

        if (useVirtualGamepad) {
            int slot = assignOscSlot();
            if (slot >= 0) {
                writeToFakeInput(slot, profile.getGamepadState());
            }
        } else {
            releaseOscSlot();
        }

        if (!initReceived || gamepadClients.isEmpty()) return;
        ExternalController primary = getFirstConnectedController();
        final boolean enabled = primary != null || useVirtualGamepad;

        for (final int port : gamepadClients) {
            addAction(() -> {
                sendData.rewind();
                sendData.put(RequestCodes.GET_GAMEPAD_STATE);
                sendData.put((byte) (enabled ? 1 : 0));
                if (enabled) {
                    sendData.putInt(useVirtualGamepad ? profile.id : primary.getDeviceId());
                    if (useVirtualGamepad) profile.getGamepadState().writeTo(sendData);
                    else primary.state.writeTo(sendData);
                }
                sendPacket(port);
            });
        }
    }
    

    
    

    public void saveGamepadState(GamepadState state) {
        writeToFakeInput(0, state);
    }

    /* ============================================================
     * VIBRATION LISTENER (for libfakeinput.so FF_RUMBLE)
     * ============================================================ */
    public void startVibrationListener() {
        if (vibrationRunning) return;
        vibrationRunning = true;
        Executors.newSingleThreadExecutor().execute(() -> {
            try {
                vibrationServer = new LocalServerSocket("winlator_vibration");
                while (vibrationRunning) {
                    LocalSocket client = vibrationServer.accept();
                    try {
                        InputStream is = client.getInputStream();
                        byte[] buf = new byte[8];
                        if (is.read(buf) == 8) {
                            int strong = (buf[0] & 0xFF) | ((buf[1] & 0xFF) << 8);
                            int weak = (buf[2] & 0xFF) | ((buf[3] & 0xFF) << 8);
                            int durationMs = (buf[4] & 0xFF) | ((buf[5] & 0xFF) << 8);
                            int slot = (buf[6] & 0xFF) | ((buf[7] & 0xFF) << 8);
                            triggerVibration(strong, weak, durationMs, slot);
                        }
                        client.close();
                    } catch (IOException ignored) {}
                }
            } catch (IOException e) {
                Log.w(TAG, "Vibration listener stopped: " + e.getMessage());
            }
        });
    }

      private void triggerVibration(int strong, int weak, int durationMs, int slot) {
        if (slot < 0 || slot >= NUM_GAMEPAD_SLOTS) return;
        Vibrator vibrator = null;
        if (slot != oscSlot && slotDeviceIds[slot] != -1) {
            InputDevice dev = InputDevice.getDevice(slotDeviceIds[slot]);
            if (dev != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    VibratorManager vm = dev.getVibratorManager();
                    int[] ids = vm.getVibratorIds();
                    if (ids.length > 0) vibrator = vm.getVibrator(ids[0]);
                } else {
                    vibrator = dev.getVibrator();
                }
            }
        }
        if (vibrator == null || !vibrator.hasVibrator()) {
            vibrator = (Vibrator) activity.getSystemService(Context.VIBRATOR_SERVICE);
        }
        if (vibrator == null || !vibrator.hasVibrator()) return;

        int intensity = Math.max(strong, weak);
        if (durationMs > 0 && intensity > 0) {
            int amp = Math.min(255, Math.max(1, (int) ((intensity / 65535.0f) * 255)));
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(durationMs, amp));
            } else {
                vibrator.vibrate(durationMs);
            }
        } else {
            vibrator.cancel();
        }
    }


    /* ============================================================
     * UDP SOCKET & PROCESS CONTROL
     * ============================================================ */
    private boolean sendPacket(int port) {
        try {
            int size = sendData.position();
            if (size == 0) return false;
            sendPacket.setAddress(localhost);
            sendPacket.setPort(port);
            socket.send(sendPacket);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    public void exec(String command) {
        command = command.trim();
        if (command.isEmpty()) return;
        String[] cmdList = command.split(" ", 2);
        final String filename = cmdList[0];
        final String parameters = cmdList.length > 1 ? cmdList[1] : "";
        addAction(() -> {
            byte[] filenameBytes = filename.getBytes();
            byte[] parametersBytes = parameters.getBytes();
            sendData.rewind();
            sendData.put(RequestCodes.EXEC);
            sendData.putInt(filenameBytes.length + parametersBytes.length + 8);
            sendData.putInt(filenameBytes.length);
            sendData.putInt(parametersBytes.length);
            sendData.put(filenameBytes);
            sendData.put(parametersBytes);
            sendPacket(CLIENT_PORT);
        });
    }

    public void killProcess(final String processName) {
        addAction(() -> {
            sendData.rewind();
            sendData.put(RequestCodes.KILL_PROCESS);
            byte[] bytes = processName.getBytes();
            sendData.putInt(bytes.length);
            sendData.put(bytes);
            sendPacket(CLIENT_PORT);
        });
    }

    public void listProcesses() {
        addAction(() -> {
            sendData.rewind();
            sendData.put(RequestCodes.LIST_PROCESSES);
            sendData.putInt(0);
            if (!sendPacket(CLIENT_PORT) && onGetProcessInfoListener != null) {
                onGetProcessInfoListener.onGetProcessInfo(0, 0, null);
            }
        });
    }

    public void setProcessAffinity(final String processName, final int affinityMask) {
        addAction(() -> {
            byte[] bytes = processName.getBytes();
            sendData.rewind();
            sendData.put(RequestCodes.SET_PROCESS_AFFINITY);
            sendData.putInt(9 + bytes.length);
            sendData.putInt(0);
            sendData.putInt(affinityMask);
            sendData.put((byte) bytes.length);
            sendData.put(bytes);
            sendPacket(CLIENT_PORT);
        });
    }

    public void setProcessAffinity(final int pid, final int affinityMask) {
        addAction(() -> {
            sendData.rewind();
            sendData.put(RequestCodes.SET_PROCESS_AFFINITY);
            sendData.putInt(9);
            sendData.putInt(pid);
            sendData.putInt(affinityMask);
            sendData.put((byte) 0);
            sendPacket(CLIENT_PORT);
        });
    }

    public void mouseEvent(int flags, int dx, int dy, int wheelDelta) {
        if (!initReceived) return;
        addAction(() -> {
            sendData.rewind();
            sendData.put(RequestCodes.MOUSE_EVENT);
            sendData.putInt(10);
            sendData.putInt(flags);
            sendData.putShort((short) dx);
            sendData.putShort((short) dy);
            sendData.putShort((short) wheelDelta);
            sendData.put((byte) ((flags & MouseEventFlags.MOVE) != 0 ? 1 : 0));
            sendPacket(CLIENT_PORT);
        });
    }

    public void keyboardEvent(byte vkey, int flags) {
        if (!initReceived) return;
        addAction(() -> {
            sendData.rewind();
            sendData.put(RequestCodes.KEYBOARD_EVENT);
            sendData.put(vkey);
            sendData.putInt(flags);
            sendPacket(CLIENT_PORT);
        });
    }

    public void bringToFront(final String processName) {
        bringToFront(processName, 0);
    }

    public void bringToFront(final String processName, final long handle) {
        addAction(() -> {
            sendData.rewind();
            sendData.put(RequestCodes.BRING_TO_FRONT);
            byte[] bytes = processName.getBytes();
            sendData.putInt(bytes.length);
            sendData.put(bytes);
            sendData.putLong(handle);
            sendPacket(CLIENT_PORT);
        });
    }

    private void addAction(Runnable action) {
        synchronized (actions) {
            actions.add(action);
            actions.notify();
        }
    }

    public OnGetProcessInfoListener getOnGetProcessInfoListener() {
        return onGetProcessInfoListener;
    }

    public void setOnGetProcessInfoListener(OnGetProcessInfoListener l) {
        synchronized (actions) {
            this.onGetProcessInfoListener = l;
        }
    }

    private void startSendThread() {
        Executors.newSingleThreadExecutor().execute(() -> {
            while (running) {
                synchronized (actions) {
                    while (initReceived && !actions.isEmpty()) actions.poll().run();
                    try {
                        actions.wait();
                    } catch (InterruptedException ignored) {}
                }
            }
        });
    }

    public void stop() {
        running = false;
        vibrationRunning = false;
        destroyFakeInputWriters();
        if (vibrationServer != null) {
            try {
                vibrationServer.close();
            } catch (IOException ignored) {}
            vibrationServer = null;
        }
        if (socket != null) {
            socket.close();
            socket = null;
        }
        synchronized (actions) {
            actions.notify();
        }
    }

    private void handleRequest(byte requestCode, final int port) {
        switch (requestCode) {
            case RequestCodes.INIT: {
                initReceived = true;
                synchronized (actions) {
                    actions.notify();
                }
                break;
            }
            case RequestCodes.GET_PROCESS: {
                if (onGetProcessInfoListener == null) return;
                receiveData.position(receiveData.position() + 4);
                int numProcesses = receiveData.getShort();
                int index = receiveData.getShort();
                int pid = receiveData.getInt();
                long memoryUsage = receiveData.getLong();
                int affinityMask = receiveData.getInt();
                boolean wow64Process = receiveData.get() == 1;
                byte[] bytes = new byte[32];
                receiveData.get(bytes);
                String name = StringUtils.fromANSIString(bytes);
                onGetProcessInfoListener.onGetProcessInfo(index, numProcesses,
                        new ProcessInfo(pid, name, memoryUsage, affinityMask, wow64Process));
                break;
            }
            case RequestCodes.GET_GAMEPAD: {
                boolean isXInput = receiveData.get() == 1;
                boolean notify = receiveData.get() == 1;
                final ControlsProfile profile = getActiveProfile();
                boolean useVirtualGamepad = profile != null && profile.isVirtualGamepad();
                ExternalController primary = getFirstConnectedController();
                final boolean enabled = isAnySlotEnabled() && (primary != null || useVirtualGamepad);

                if (enabled && notify) {
                    if (!gamepadClients.contains(port)) gamepadClients.add(port);
                } else {
                    gamepadClients.remove(Integer.valueOf(port));
                }

                addAction(() -> {
                    sendData.rewind();
                    sendData.put(RequestCodes.GET_GAMEPAD);
                    if (enabled) {
                        sendData.putInt(!useVirtualGamepad ? primary.getDeviceId() : profile.id);
                        sendData.put(dinputMapperType);
                        byte[] bytes = (useVirtualGamepad ? profile.getName() : primary.getName()).getBytes();
                        sendData.putInt(bytes.length);
                        sendData.put(bytes);
                    } else {
                        sendData.putInt(0);
                    }
                    sendPacket(port);
                });
                break;
            }
            case RequestCodes.GET_GAMEPAD_STATE: {
                int gamepadId = receiveData.getInt();
                final ControlsProfile profile = getActiveProfile();
                boolean useVirtualGamepad = profile != null && profile.isVirtualGamepad();
                ExternalController primary = getFirstConnectedController();
                final boolean enabled = isAnySlotEnabled() && (primary != null || useVirtualGamepad);

                addAction(() -> {
                    sendData.rewind();
                    sendData.put(RequestCodes.GET_GAMEPAD_STATE);
                    sendData.put((byte) (enabled ? 1 : 0));
                    if (enabled) {
                        sendData.putInt(gamepadId);
                        if (useVirtualGamepad) profile.getGamepadState().writeTo(sendData);
                        else primary.state.writeTo(sendData);
                    }
                    sendPacket(port);
                });
                break;
            }
            case RequestCodes.RELEASE_GAMEPAD: {
                gamepadClients.clear();
                resetFakeInput();
                break;
            }
            case RequestCodes.CURSOR_POS_FEEDBACK: {
                short x = receiveData.getShort();
                short y = receiveData.getShort();
                break;
            }
        }
    }

    public void start() {
        try {
            localhost = InetAddress.getLocalHost();
        } catch (UnknownHostException e) {
            try {
                localhost = InetAddress.getByName("127.0.0.1");
            } catch (UnknownHostException ignored) {}
        }

        deployNativeLib();
        initFakeInputWriters();
        startVibrationListener();
        running = true;
        startSendThread();
        Executors.newSingleThreadExecutor().execute(() -> {
            try {
                socket = new DatagramSocket(null);
                socket.setReuseAddress(true);
                socket.bind(new InetSocketAddress((InetAddress) null, SERVER_PORT));
                while (running) {
                    socket.receive(receivePacket);
                    synchronized (actions) {
                        receiveData.rewind();
                        byte requestCode = receiveData.get();
                        handleRequest(requestCode, receivePacket.getPort());
                    }
                }
            } catch (IOException e) {
                Log.e(TAG, "Socket error: " + e.getMessage());
            }
        });
    }

    public byte getDInputMapperType() {
        return dinputMapperType;
    }

    public void setDInputMapperType(byte type) {
        this.dinputMapperType = type;
    }

    public byte getInputTypeFlags() {
        return inputTypeFlags;
    }

    public void setInputTypeFlags(byte flags) {
        this.inputTypeFlags = flags;
    }

    public ExternalController getCurrentController() {
        return getFirstConnectedController();
    }
}