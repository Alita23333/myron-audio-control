package dev.myron.audio;

import android.os.IBinder;
import android.os.Process;
import android.system.Os;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Method;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

/** Controls the factory-flat GEQ of Dolby profile 0 only. */
public final class Clarity {
    private static final int MUSIC = 3;
    private static final int SPEAKER = 2;
    private static final int GEQ = 110;
    private static final int[] FLAT = new int[20];
    // DAX raw units, 47 Hz through 19688 Hz. Order follows dax-default.xml.
    private static final int[] SMALL = {0, 16, -20, -6, 64, 72, 54, 43, 38, 32, 44, 60, -12, 2, 78, 76, -12, -16, 2, 0};
    private static final int[] MEDIUM = {0, 6, -12, -4, 46, 40, 34, 20, -4, -6, 30, 22, -14, 0, 42, 44, -20, -26, -10, 0};
    private static final int[] LARGE = {0, 0, -12, -6, 36, 24, 12, -6, -26, -20, 42, 8, -24, -12, 26, 28, -28, -38, -12, 0};

    private final File root;
    private final File runtime;
    private final File marker;
    private final String boot;
    private final Method route;
    private final Method playing;
    private final Method mode;
    private final Object audio;
    private final Class<?> dax;
    private Object effect;
    private String lastState = "";

    private static String read(File file) throws Exception {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).trim();
    }

    private Clarity(File root) throws Exception {
        this.root = root;
        runtime = new File(root, "runtime");
        marker = new File(runtime, "clarity-owned");
        boot = read(new File("/proc/sys/kernel/random/boot_id"));
        Class<?> system = Class.forName("android.media.AudioSystem");
        route = system.getMethod("getDevicesForStream", int.class);
        playing = system.getMethod("isStreamActive", int.class, int.class);
        Object binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, "audio");
        audio = Class.forName("android.media.IAudioService$Stub")
                .getMethod("asInterface", IBinder.class).invoke(null, binder);
        mode = Class.forName("android.media.IAudioService").getMethod("getMode");
        dax = Class.forName("com.dolby.dax.DolbyAudioEffect");
    }

    private void status(String state) throws Exception {
        if (state.equals(lastState)) return;
        JSONObject data = new JSONObject().put("bootId", boot).put("pid", Process.myPid())
                .put("state", state).put("owned", marker.exists());
        File tmp = new File(runtime, "clarity.tmp");
        Files.write(tmp.toPath(), data.toString().getBytes(StandardCharsets.UTF_8));
        Os.rename(tmp.getPath(), new File(runtime, "clarity.json").getPath());
        lastState = state;
    }

    private Object call(String method) throws Exception {
        return dax.getMethod(method).invoke(effect);
    }

    private int[] gains() throws Exception {
        return (int[])dax.getMethod("getDapParameter", int.class, int.class).invoke(effect, 0, GEQ);
    }

    private void write(int[] values) throws Exception {
        if (!Boolean.TRUE.equals(call("hasControl"))) throw new IllegalStateException("control lost");
        dax.getMethod("setDapParameter", int.class, int.class, int[].class)
                .invoke(effect, 0, GEQ, values);
        Thread.sleep(120);
        if (!Arrays.equals(values, gains())) throw new IllegalStateException("GEQ readback failed");
    }

    private static boolean ours(int[] gains) {
        return Arrays.equals(gains, SMALL) || Arrays.equals(gains, MEDIUM) || Arrays.equals(gains, LARGE);
    }

    private void connect() throws Exception {
        if (effect == null) effect = dax.getConstructor(int.class, int.class).newInstance(0, 0);
    }

    private void release() throws Exception {
        if (effect != null) {
            try { call("release"); } finally { effect = null; }
        }
    }

    private void restore() throws Exception {
        if (!marker.exists()) return;
        connect();
        // If another owner edited the EQ, preserve their values.
        int[] current = gains();
        if (ours(current)) write(FLAT);
        else if (current == null || current.length != 20) throw new IllegalStateException("invalid GEQ");
        Files.deleteIfExists(marker.toPath());
    }

    private String target() throws Exception {
        if (!Boolean.TRUE.equals(playing.invoke(null, MUSIC, 0))) return "idle";
        if (!Integer.valueOf(SPEAKER).equals(route.invoke(null, MUSIC))
                || !Integer.valueOf(0).equals(mode.invoke(audio))) return "route";
        connect();
        if (!Boolean.TRUE.equals(call("getEnabled"))) return "off";
        if (!Integer.valueOf(0).equals(call("getProfile"))) return "profile";
        if (!Boolean.TRUE.equals(dax.getMethod("isGeqEnabled", int.class).invoke(effect, 0)))
            return "eq_off";
        return (String)dax.getMethod("getSelectedTuningDevice", int.class).invoke(effect, 0);
    }

    private void update() throws Exception {
        String state = target();
        int[] desired;
        switch (state) {
            case "small_mode_speaker": desired = SMALL; break;
            case "medium_mode_speaker": desired = MEDIUM; break;
            case "large_mode_speaker": desired = LARGE; break;
            default:
                restore();
                release();
                status(state);
                return;
        }
        int[] current = gains();
        if (!Arrays.equals(current, FLAT) && !(marker.exists() && ours(current))) {
            restore();
            release();
            status("custom");
            return;
        }
        if (!Arrays.equals(current, desired)) {
            if (!marker.exists()) {
                // Journal before the first write, including across abrupt restarts.
                try (FileOutputStream out = new FileOutputStream(marker)) {
                    out.write(1);
                    out.getFD().sync();
                }
            }
            write(desired);
        }
        status(state);
    }

    private boolean enabled() throws Exception {
        File ready = new File(runtime, "boot-ready");
        return ready.exists() && boot.equals(read(ready))
                && new JSONObject(read(new File(runtime, "current/config.json"))).optBoolean("clarity", false);
    }

    private void run(boolean cleanup) throws Exception {
        try (RandomAccessFile file = new RandomAccessFile(new File(runtime, "clarity.lock"), "rw");
             FileLock lock = cleanup ? file.getChannel().lock() : file.getChannel().tryLock()) {
            if (lock == null) return;
            try {
                restore();
                if (cleanup || !enabled()) return;
                while (!new File(root,"disable").exists() && !new File(root,"remove").exists()
                        && !new File(runtime,"clarity-stop").exists()) {
                    update();
                    Thread.sleep(effect == null ? 1500 : 500);
                }
            } finally {
                try {
                    restore();
                    status("stopped");
                } finally { release(); }
            }
        }
    }

    public static void main(String[] args) throws Exception {
        File root = new File(System.getenv("CLASSPATH")).getParentFile().getParentFile();
        new Clarity(root).run(args.length == 1 && "restore".equals(args[0]));
    }
}
