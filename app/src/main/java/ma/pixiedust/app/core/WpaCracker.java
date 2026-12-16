package ma.pixiedust.app.core;

import android.os.Handler;
import android.os.Looper;

import com.chaquo.python.PyObject;
import com.chaquo.python.Python;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class WpaCracker {

    public interface Listener {
        void onCrackState();
    }

    public static final class HashInfo {
        public boolean ok;
        public String error = "";
        public int valid;
        public int invalid;
        public final List<String> ssids = new ArrayList<>();
        public final List<String> bssids = new ArrayList<>();
        public final List<String> pairs = new ArrayList<>();
    }

    public interface HashInfoCallback {
        void onHashInfo(HashInfo info);
    }

    public interface WordCountCallback {
        void onWordCount(int total);
    }

    public interface ConvertCallback {
        void onConverted(boolean ok, String error, int hashes);
    }

    public static final class StopFlag {
        volatile boolean stop;

        public boolean shouldStop() {
            return stop;
        }
    }

    private static final String MODULE = "pixie_android.cracker";

    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Listener> listeners = new ArrayList<>();
    private final ExecutorService prep = Executors.newSingleThreadExecutor();
    private final StopFlag stopFlag = new StopFlag();

    private volatile long lastProgressFire = 0L;

    public volatile boolean running;
    public volatile boolean finished;
    public volatile boolean found;
    public volatile boolean celebrated;
    public volatile boolean cancelled;
    public volatile int tried;
    public volatile int total;
    public volatile float speed;
    public volatile float seconds;
    public volatile String password = "";
    public volatile String ssid = "";
    public volatile String bssid = "";
    public volatile String kind = "";
    public volatile String error = "";
    public volatile String hashPath = "";
    public volatile String wordPath = "";
    public volatile String currentWord = "";
    public volatile String hashLabel = "";
    public volatile String wordLabel = "";
    public volatile long startedAt;

    public void addListener(Listener listener) {
        if (!listeners.contains(listener)) {
            listeners.add(listener);
        }
    }

    public void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    private void fire() {
        main.post(() -> {
            for (Listener listener : listeners) {
                listener.onCrackState();
            }
        });
    }

    public static volatile float engineRate;

    public void measureEngine(final Runnable onDone) {
        if (engineRate > 0f || running) {
            main.post(onDone);
            return;
        }
        prep.submit(() -> {
            float rate = 0f;
            try {
                PyObject res = Python.getInstance()
                        .getModule("pixie_android.wpa_native")
                        .callAttr("bench", 0.25, threads());
                if (bool(res.callAttr("get", "available"))) {
                    rate = (float) doubleOf(res.callAttr("get", "rate"));
                }
            } catch (Throwable ignored) {
            }
            if (rate > 0f) {
                engineRate = rate;
            }
            main.post(onDone);
        });
    }

    public void inspect(String path, HashInfoCallback callback) {
        prep.submit(() -> {
            HashInfo info = new HashInfo();
            try {
                PyObject res = module().callAttr("inspect_hash_file", path);
                info.ok = bool(res.callAttr("get", "ok"));
                info.error = str(res.callAttr("get", "error"));
                info.valid = intOf(res.callAttr("get", "valid"));
                info.invalid = intOf(res.callAttr("get", "invalid"));
                PyObject networks = res.callAttr("get", "networks");
                for (PyObject net : networks.asList()) {
                    info.ssids.add(str(net.callAttr("get", "ssid")));
                    info.bssids.add(str(net.callAttr("get", "bssid")));
                    info.pairs.add(str(net.callAttr("get", "pairs")));
                }
            } catch (Throwable t) {
                info.ok = false;
                info.error = message(t);
            }
            main.post(() -> callback.onHashInfo(info));
        });
    }

    public void countWords(String path, String hashPath, WordCountCallback callback) {
        prep.submit(() -> {
            int counted = 0;
            try {
                counted = intOf(module().callAttr("count_words", path,
                        hashPath == null ? "" : hashPath));
            } catch (Throwable ignored) {
            }
            int value = counted;
            main.post(() -> callback.onWordCount(value));
        });
    }

    public void convertCapture(String source, String dest, ConvertCallback callback) {
        prep.submit(() -> {
            boolean ok = false;
            String error = "";
            int hashes = 0;
            try {
                PyObject result = Python.getInstance()
                        .getModule("pixie_android.capture_convert")
                        .callAttr("convert_to_file", source, dest);
                ok = bool(result.callAttr("get", "ok"));
                error = str(result.callAttr("get", "error"));
                hashes = intOf(result.callAttr("get", "hashes"));
            } catch (Throwable exc) {
                error = exc.getMessage() == null ? "convert_failed" : exc.getMessage();
            }
            boolean done = ok;
            String why = error;
            int lines = hashes;
            main.post(() -> callback.onConverted(done, why, lines));
        });
    }

    public void start(String hashes, String words, int candidates) {
        if (running) {
            return;
        }
        hashPath = hashes;
        wordPath = words;
        password = "";
        ssid = "";
        bssid = "";
        kind = "";
        error = "";
        tried = 0;
        total = candidates;
        speed = 0f;
        seconds = 0f;
        found = false;
        celebrated = false;
        cancelled = false;
        finished = false;
        running = true;
        startedAt = android.os.SystemClock.uptimeMillis();
        currentWord = "";
        stopFlag.stop = false;
        fire();

        Thread thread = new Thread(this::run, "wpa-cracker");
        thread.setDaemon(true);
        thread.setPriority(Thread.MAX_PRIORITY);
        thread.start();
    }

    public void stop() {
        stopFlag.stop = true;
        fire();
    }

    public void clearResult() {
        if (running) {
            return;
        }
        found = false;
        celebrated = false;
        cancelled = false;
        finished = false;
        password = "";
        ssid = "";
        bssid = "";
        kind = "";
        error = "";
        tried = 0;
        speed = 0f;
        seconds = 0f;
        startedAt = 0L;
        currentWord = "";
        fire();
    }

    @SuppressWarnings("unused")
    public void onWord(String word) {
        currentWord = word;
    }

    @SuppressWarnings("unused")
    public void onProgress(int count, int size, float rate) {
        tried = count;
        total = size;
        speed = rate;
        seconds = 0f;
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastProgressFire >= 200L) {
            lastProgressFire = now;
            fire();
        }
    }

    private void run() {
        try {
            android.os.Process.setThreadPriority(
                    android.os.Process.THREAD_PRIORITY_FOREGROUND);
        } catch (Exception ignored) {
        }
        try {
            PyObject cb = Python.getInstance().getModule("pixie_android.android_cb");
            PyObject res = module().callAttr("crack",
                    hashPath, wordPath, threads(), total,
                    cb.callAttr("wrap_progress", this),
                    cb.callAttr("wrap_stop", stopFlag),
                    cb.callAttr("wrap_word", this));

            boolean ok = bool(res.callAttr("get", "ok"));
            if (!ok) {
                error = str(res.callAttr("get", "error"));
            }
            found = bool(res.callAttr("get", "found"));
            cancelled = bool(res.callAttr("get", "cancelled"));
            password = str(res.callAttr("get", "password"));
            ssid = str(res.callAttr("get", "ssid"));
            bssid = str(res.callAttr("get", "bssid"));
            kind = str(res.callAttr("get", "kind"));
            tried = intOf(res.callAttr("get", "tried"));
            total = intOf(res.callAttr("get", "total"));
            seconds = (float) doubleOf(res.callAttr("get", "seconds"));
        } catch (Throwable t) {
            error = message(t);
        } finally {
            running = false;
            finished = true;
            speed = 0f;
            currentWord = "";
            fire();
        }
    }

    private static int threads() {
        int cores = Runtime.getRuntime().availableProcessors();
        return Math.max(1, Math.min(8, cores));
    }

    private PyObject module() {
        return Python.getInstance().getModule(MODULE);
    }

    private static boolean bool(PyObject value) {
        return value != null && value.toBoolean();
    }

    private static String str(PyObject value) {
        return value == null ? "" : value.toString();
    }

    private static int intOf(PyObject value) {
        return value == null ? 0 : value.toInt();
    }

    private static double doubleOf(PyObject value) {
        return value == null ? 0d : value.toDouble();
    }

    private static String message(Throwable t) {
        String text = t.getMessage();
        return text == null || text.trim().isEmpty() ? t.getClass().getSimpleName() : text;
    }
}
