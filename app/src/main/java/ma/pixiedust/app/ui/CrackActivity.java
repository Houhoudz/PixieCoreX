package ma.pixiedust.app.ui;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.view.View;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.json.JSONArray;
import org.json.JSONObject;

import ma.pixiedust.app.PixieApp;
import ma.pixiedust.app.R;
import ma.pixiedust.app.core.HistoryStore;
import ma.pixiedust.app.core.WpaCracker;
import ma.pixiedust.app.databinding.ActivityCrackBinding;
import ma.pixiedust.app.service.AttackService;

public class CrackActivity extends AppCompatActivity implements WpaCracker.Listener {

    public static final String EXTRA_HASH_URI = "ma.pixiedust.app.extra.HASH_URI";
    public static final String EXTRA_HASH_PATH = "ma.pixiedust.app.extra.HASH_PATH";

    private static final String SOURCE_BUILTIN = "builtin";
    private static final String SOURCE_SSID = "ssid";
    private static final String SOURCE_MASK = "mask:";
    private static final int MAX_MASK_KEYSPACE = 10_000_000;

    private static final String ROCKYOU_BASE = "https://raw.githubusercontent.com/"
            + "mohadexter/Pixie-Dust-capture-handshake-for-android-without-root"
            + "/main/wordlists/";
    private static final String WORDLIST_CATALOG = "catalog.json";
    private static final String WORDLIST_LISTING = "https://api.github.com/repos/"
            + "mohadexter/Pixie-Dust-capture-handshake-for-android-without-root"
            + "/contents/wordlists?ref=main";
    private static final String LISTING_CACHE = ".listing2.json";

    private static final int REQ_NOTIF = 5001;

    private ActivityCrackBinding b;
    private WpaCracker cracker;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private ActivityResultLauncher<String[]> pickHashes;
    private ActivityResultLauncher<String[]> pickWords;

    private int wordTotal;
    private int hashValid;
    private String hashMetaText = "";
    private boolean hashOk;
    private boolean importing;
    private boolean saved;
    private boolean resumed;
    private Runnable wordTick;

    private boolean crackServiceOn;
    private boolean listenerAttached;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        b = ActivityCrackBinding.inflate(getLayoutInflater());
        setContentView(b.getRoot());
        Ui.paintSystemBars(this);

        cracker = PixieApp.from(this).cracker();
        attachListener();

        pickHashes = registerForActivityResult(new ActivityResultContracts.OpenDocument(),
                uri -> {
                    if (uri != null) {
                        importFile(uri, true);
                    }
                });
        pickWords = registerForActivityResult(new ActivityResultContracts.OpenDocument(),
                uri -> {
                    if (uri != null) {
                        importFile(uri, false);
                    }
                });

        b.btnBack.setOnClickListener(v -> leave());
        b.rowHashes.setOnClickListener(v -> pickHashes.launch(new String[]{"*/*"}));
        b.rowWords.setOnClickListener(v -> openWordSource());
        b.btnStart.setOnClickListener(v -> primaryAction());
        b.btnCopy.setOnClickListener(v -> copyPassword());
        b.btnSave.setOnClickListener(v -> saveResult());
        b.resultValue.setOnLongClickListener(v -> {
            copyPassword();
            return true;
        });

        wordTick = new Runnable() {
            @Override
            public void run() {
                if (cracker == null || !cracker.running) {
                    return;
                }
                String word = sanitizeWord(cracker.currentWord);
                if (!word.equals(b.liveWord.getText().toString())) {
                    b.liveWord.setText(word);
                }
                main.postDelayed(this, 120);
            }
        };

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                leave();
            }
        });

        if (!cracker.hashPath.isEmpty()) {
            cracker.inspect(cracker.hashPath, this::onHashInfo);
        }
        if (!cracker.wordPath.isEmpty()) {
            cracker.countWords(cracker.wordPath, cracker.hashPath, total -> {
                wordTotal = total;
                render();
            });
        }
        render();

        cracker.measureEngine(this::render);

        if (savedInstanceState == null) {
            openHandedOffHash();
        }
    }

    private void openHandedOffHash() {
        Intent intent = getIntent();
        if (intent == null) {
            return;
        }
        String uri = intent.getStringExtra(EXTRA_HASH_URI);
        if (uri != null && !uri.trim().isEmpty()) {
            intent.removeExtra(EXTRA_HASH_URI);
            try {
                importFile(Uri.parse(uri), true);
            } catch (Exception ignored) {
                Ui.toast(this, R.string.crack_import_failed);
            }
            return;
        }
        String path = intent.getStringExtra(EXTRA_HASH_PATH);
        if (path != null && !path.trim().isEmpty()) {
            intent.removeExtra(EXTRA_HASH_PATH);
            File file = new File(path);
            if (!file.isFile()) {
                Ui.toast(this, R.string.crack_import_failed);
                return;
            }
            importFile(Uri.fromFile(file), true);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        attachListener();
        if (cracker.running) {
            AttackService.startForCrack(this);
            crackServiceOn = true;
        }
        render();
        if (cracker.running && wordTick != null) {
            main.removeCallbacks(wordTick);
            main.post(wordTick);
        }
    }

    @Override
    protected void onPause() {
        resumed = false;
        if (wordTick != null) {
            main.removeCallbacks(wordTick);
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (!cracker.running) {
            detachListener();
        }
        io.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onCrackState() {
        if (cracker.running && !crackServiceOn) {
            AttackService.startForCrack(this);
            crackServiceOn = true;
        }
        if (cracker.running && resumed && wordTick != null) {
            main.removeCallbacks(wordTick);
            main.post(wordTick);
        }
        if (resumed && !isDestroyed()) {
            render();
        }
    }

    private void attachListener() {
        if (!listenerAttached) {
            cracker.addListener(this);
            listenerAttached = true;
        }
    }

    private void detachListener() {
        if (listenerAttached) {
            cracker.removeListener(this);
            listenerAttached = false;
        }
    }

    // ------------------------------------------------------------------ files

    private void importFile(Uri uri, boolean hashes) {
        if (cracker.running) {
            return;
        }
        importing = true;
        render();
        io.submit(() -> {
            String name = displayName(uri);
            File dir = new File(getCacheDir(), "crack");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            File dest = new File(dir, hashes ? "hashes.hc22000" : "wordlist.txt");
            boolean ok = copy(uri, dest);

            if (ok && hashes && (isCaptureName(name) || looksLikeCapture(dest))) {
                File converted = new File(dir, "converted.hc22000");
                //noinspection ResultOfMethodCallIgnored
                converted.delete();
                main.post(() -> {
                    hashMetaText = getString(R.string.crack_converting);
                    render();
                });
                cracker.convertCapture(dest.getAbsolutePath(), converted.getAbsolutePath(),
                        (good, error, lines) -> {
                            importing = false;
                            if (!good) {
                                hashMetaText = "";
                                hashOk = false;
                                Ui.toast(this, R.string.crack_convert_failed);
                                render();
                                return;
                            }
                            resetForNewFiles();
                            applyHashes(converted, name);
                        });
                return;
            }

            main.post(() -> {
                importing = false;
                if (!ok) {
                    Ui.toast(this, R.string.crack_import_failed);
                    render();
                    return;
                }
                resetForNewFiles();
                if (hashes) {
                    applyHashes(dest, name);
                } else {
                    cracker.wordPath = dest.getAbsolutePath();
                    cracker.wordLabel = name;
                    wordTotal = 0;
                    cracker.countWords(cracker.wordPath, cracker.hashPath, total -> {
                        wordTotal = total;
                        render();
                    });
                    render();
                }
            });
        });
    }

    private void resetForNewFiles() {
        cracker.clearResult();
        saved = false;
        cracker.celebrated = false;
    }

    private void applyHashes(File file, String label) {
        cracker.hashPath = file.getAbsolutePath();
        cracker.hashLabel = label;
        hashMetaText = "";
        hashOk = false;
        cracker.inspect(cracker.hashPath, this::onHashInfo);
        if (!cracker.wordPath.isEmpty()) {
            cracker.countWords(cracker.wordPath, cracker.hashPath, total -> {
                wordTotal = total;
                render();
            });
        }
        render();
    }

    private static boolean isCaptureName(String name) {
        String lower = name == null ? "" : name.toLowerCase(Locale.US);
        return lower.endsWith(".pcap") || lower.endsWith(".pcapng") || lower.endsWith(".cap");
    }

    private static boolean looksLikeCapture(File file) {
        try (InputStream in = new FileInputStream(file)) {
            byte[] head = new byte[4];
            if (in.read(head) < 4) {
                return false;
            }
            int b0 = head[0] & 0xff;
            int b1 = head[1] & 0xff;
            int b2 = head[2] & 0xff;
            int b3 = head[3] & 0xff;
            return (b0 == 0xd4 && b1 == 0xc3 && b2 == 0xb2 && b3 == 0xa1)
                    || (b0 == 0xa1 && b1 == 0xb2 && b2 == 0xc3 && b3 == 0xd4)
                    || (b0 == 0x4d && b1 == 0x3c && b2 == 0xb2 && b3 == 0xa1)
                    || (b0 == 0xa1 && b1 == 0xb2 && b2 == 0x3c && b3 == 0x4d)
                    || (b0 == 0x0a && b1 == 0x0d && b2 == 0x0d && b3 == 0x0a);
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean copy(Uri uri, File dest) {
        try (InputStream in = getContentResolver().openInputStream(uri);
             FileOutputStream out = new FileOutputStream(dest)) {
            if (in == null) {
                return false;
            }
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return true;
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            dest.delete();
            return false;
        }
    }

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int index = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0) {
                    String name = c.getString(index);
                    if (name != null && !name.trim().isEmpty()) {
                        return name;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        String last = uri.getLastPathSegment();
        return last == null ? "file" : last;
    }

    private void onHashInfo(WpaCracker.HashInfo info) {
        hashValid = info.valid;
        hashOk = info.ok;
        if (!info.ok) {
            hashMetaText = "no_valid_hashes".equals(info.error)
                    ? getString(R.string.crack_hashes_bad)
                    : getString(R.string.crack_hashes_unreadable);
        } else {
            String ssid = info.ssids.isEmpty() || info.ssids.get(0).isEmpty()
                    ? getString(R.string.scan_hidden) : info.ssids.get(0);
            String pairs = info.pairs.isEmpty() ? "" : info.pairs.get(0);
            if (info.ssids.size() > 1) {
                hashMetaText = getString(R.string.crack_hashes_meta_more,
                        info.valid, ssid, pairs, info.ssids.size() - 1);
            } else {
                hashMetaText = getString(R.string.crack_hashes_meta,
                        info.valid, ssid, pairs);
            }
        }
        render();
    }

    // ----------------------------------------------------------- word sources

    private void openWordSource() {
        if (cracker.running || importing) {
            return;
        }
        String[] items = {
                getString(R.string.crack_source_file),
                getString(R.string.crack_source_builtin),
                getString(R.string.crack_source_ssid),
                getString(R.string.crack_source_mask),
                getString(R.string.crack_source_rockyou),
        };
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.crack_source_title)
                .setItems(items, (dialog, which) -> {
                    if (which == 0) {
                        pickWords.launch(new String[]{"*/*"});
                    } else if (which == 1) {
                        useGenerated(SOURCE_BUILTIN,
                                getString(R.string.crack_source_builtin_label));
                    } else if (which == 2) {
                        useGenerated(SOURCE_SSID,
                                getString(R.string.crack_source_ssid_label));
                    } else if (which == 3) {
                        askMask();
                    } else {
                        openWordlistCatalog();
                    }
                })
                .show();
    }

    private void openWordlistCatalog() {
        if (cracker.running || importing) {
            return;
        }
        AlertDialog loading = new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.crack_rockyou_title)
                .setMessage(R.string.crack_importing)
                .setNegativeButton(R.string.generic_cancel, null)
                .create();
        loading.show();
        io.submit(() -> {
            File dir = new File(getFilesDir(), "wordlists");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            File listing = new File(dir, LISTING_CACHE);
            fetchListing(listing);
            //noinspection ResultOfMethodCallIgnored
            new File(dir, ".listing.json").delete();

            Set<String> present = new HashSet<>();
            List<WordlistEntry> discovered = readListing(listing, present);
            List<WordlistEntry> entries = new ArrayList<>();
            Set<String> claimed = new HashSet<>();
            File catalog = new File(dir, WORDLIST_CATALOG);
            if (present.contains(WORDLIST_CATALOG)) {
                fetchCatalog(catalog);
                readCatalog(catalog, entries, claimed, present);
            } else {
                //noinspection ResultOfMethodCallIgnored
                catalog.delete();
            }
            for (WordlistEntry entry : discovered) {
                if (!claimed.contains(entry.file)) {
                    entries.add(entry);
                }
            }
            List<WordlistEntry> found = entries;
            main.post(() -> {
                loading.dismiss();
                if (found.isEmpty()) {
                    Ui.toast(this, R.string.crack_rockyou_failed);
                    return;
                }
                String[] labels = new String[found.size()];
                for (int i = 0; i < labels.length; i++) {
                    labels[i] = found.get(i).label();
                }
                new MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.crack_rockyou_title)
                        .setItems(labels, (dialog, which) -> downloadWordlist(found.get(which)))
                        .show();
            });
        });
    }

    private void downloadWordlist(WordlistEntry entry) {
        File dir = new File(getFilesDir(), "wordlists");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        File target = new File(dir, entry.id + ".txt");
        if (target.isFile() && target.length() > 0L) {
            applyWordFile(target, entry.label());
            Ui.toast(this, R.string.crack_rockyou_ready);
            return;
        }

        ProgressBar bar = new ProgressBar(this, null,
                android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        int pad = Math.round(20f * getResources().getDisplayMetrics().density);
        bar.setPadding(pad, pad, pad, pad);
        TextView status = new TextView(this);
        status.setPadding(pad, 0, pad, 0);
        status.setTextDirection(View.TEXT_DIRECTION_LTR);
        status.setText(entry.size > 0L
                ? String.format(Locale.US, "0%%  ·  %s / %s", sizeLabel(0L), sizeLabel(entry.size))
                : String.format(Locale.US, "0%%"));
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.addView(status);
        box.addView(bar);
        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle(entry.name)
                .setMessage(R.string.crack_rockyou_body)
                .setView(box)
                .setNegativeButton(R.string.generic_cancel, null)
                .create();
        dialog.show();

        importing = true;
        render();
        io.submit(() -> {
            File tmp = new File(getCacheDir(), "wordlist.download");
            File unpacked = new File(dir, entry.id + ".txt.part");
            String error = "";
            try {
                //noinspection ResultOfMethodCallIgnored
                unpacked.delete();
                Progress progress = (percent, done, total) -> main.post(() -> {
                    bar.setProgress(percent);
                    status.setText(total > 0L
                            ? String.format(Locale.US, "%d%%  ·  %s / %s",
                                    percent, sizeLabel(done), sizeLabel(total))
                            : String.format(Locale.US, "%d%%  ·  %s",
                                    percent, sizeLabel(done)));
                });
                if (!entry.parts.isEmpty()) {
                    downloadParts(entry, tmp, progress);
                } else {
                    download(entry.url(), tmp, progress);
                    verify(tmp, entry.sha256);
                    verifyGitBlob(tmp, entry.sha1);
                }
                main.post(() -> status.setText(R.string.crack_importing));
                int counted = unpack(tmp, unpacked);
                if (!unpacked.renameTo(target)) {
                    copy(unpacked, target);
                    //noinspection ResultOfMethodCallIgnored
                    unpacked.delete();
                }
                if (counted > 0) {
                    writeCount(target, counted);
                }
            } catch (Exception exc) {
                //noinspection ResultOfMethodCallIgnored
                unpacked.delete();
                error = exc.getMessage() == null ? "download_failed" : exc.getMessage();
            } finally {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
            String failure = error;
            main.post(() -> {
                importing = false;
                dialog.dismiss();
                if (!failure.isEmpty() || !target.isFile() || target.length() == 0L) {
                    Ui.toast(this, R.string.crack_rockyou_failed);
                    render();
                    return;
                }
                applyWordFile(target, entry.label());
                Ui.toast(this, R.string.crack_rockyou_ready);
            });
        });
    }

    private void fetchCatalog(File dest) {
        File fresh = new File(getCacheDir(), WORDLIST_CATALOG);
        try {
            download(ROCKYOU_BASE + WORDLIST_CATALOG, fresh, null);
            //noinspection ResultOfMethodCallIgnored
            if (!fresh.renameTo(dest)) {
                copy(fresh, dest);
            }
        } catch (Exception ignored) {
        } finally {
            //noinspection ResultOfMethodCallIgnored
            fresh.delete();
        }
    }

    private void fetchListing(File dest) {
        File fresh = new File(getCacheDir(), "wordlists.listing");
        try {
            download(WORDLIST_LISTING, fresh, null);
            String text = readText(fresh);
            if (!text.trim().startsWith("[")) {
                throw new IllegalStateException("not a listing");
            }
            //noinspection ResultOfMethodCallIgnored
            if (!fresh.renameTo(dest)) {
                copy(fresh, dest);
            }
        } catch (Exception ignored) {
        } finally {
            //noinspection ResultOfMethodCallIgnored
            fresh.delete();
        }
    }

    private static void readCatalog(File file, List<WordlistEntry> out,
                                    Set<String> claimed, Set<String> present) {
        if (!file.isFile() || file.length() == 0L) {
            return;
        }
        try {
            JSONArray lists = new JSONObject(readText(file)).optJSONArray("lists");
            for (int i = 0; lists != null && i < lists.length(); i++) {
                try {
                    WordlistEntry entry = new WordlistEntry(lists.getJSONObject(i));
                    if (!entry.existsIn(present)) {
                        continue;
                    }
                    out.add(entry);
                    if (!entry.file.isEmpty()) {
                        claimed.add(entry.file);
                    }
                    claimed.addAll(entry.parts);
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static List<WordlistEntry> readListing(File file, Set<String> present) {
        List<WordlistEntry> out = new ArrayList<>();
        if (!file.isFile() || file.length() == 0L) {
            return out;
        }
        try {
            JSONArray files = new JSONArray(readText(file));
            for (int i = 0; i < files.length(); i++) {
                JSONObject item = files.optJSONObject(i);
                if (item == null) {
                    continue;
                }
                String name = item.optString("name", "");
                present.add(name);
                if (!"file".equals(item.optString("type"))) {
                    continue;
                }
                if (!name.matches("[A-Za-z0-9._-]+")) {
                    continue;
                }
                String lower = name.toLowerCase(Locale.US);
                if (!lower.endsWith(".gz") && !lower.endsWith(".txt") && !lower.endsWith(".zip")) {
                    continue;
                }
                try {
                    out.add(new WordlistEntry(name,
                            item.optLong("size", 0L), item.optString("sha", "")));
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private static final class WordlistEntry {
        final String id;
        final String name;
        final String file;
        final String url;
        final List<String> parts = new ArrayList<>();
        final long size;
        final int words;
        final String sha256;
        final String sha1;

        WordlistEntry(JSONObject json) throws Exception {
            id = json.getString("id");
            if (!id.matches("[A-Za-z0-9._-]+")) {
                throw new IllegalArgumentException("bad id");
            }
            name = json.optString("name", id);
            file = json.optString("file", "");
            url = file.isEmpty() ? "" : ROCKYOU_BASE + file;
            size = json.optLong("size", 0L);
            words = json.optInt("words", 0);
            sha256 = json.optString("sha256", "");
            sha1 = json.optString("sha1", "");
            JSONArray pieces = json.optJSONArray("parts");
            for (int i = 0; pieces != null && i < pieces.length(); i++) {
                String part = pieces.getString(i);
                if (!part.matches("[A-Za-z0-9._-]+")) {
                    throw new IllegalArgumentException("bad part");
                }
                parts.add(part);
            }
            if (parts.isEmpty() && file.isEmpty()) {
                throw new IllegalArgumentException("empty list");
            }
        }

        boolean existsIn(Set<String> present) {
            if (!parts.isEmpty()) {
                for (String part : parts) {
                    if (!present.contains(part)) {
                        return false;
                    }
                }
                return true;
            }
            return !file.isEmpty() && present.contains(file);
        }

        WordlistEntry(String fileName, long bytes, String blob) throws Exception {
            id = idOf(fileName);
            if (id.isEmpty()) {
                throw new IllegalArgumentException("bad name");
            }
            name = id;
            file = fileName;
            url = ROCKYOU_BASE + fileName;
            size = bytes;
            words = 0;
            sha256 = "";
            sha1 = blob;
        }

        private static String idOf(String fileName) {
            String id = fileName;
            for (String suffix : new String[]{".gz", ".zip", ".txt"}) {
                if (id.toLowerCase(Locale.US).endsWith(suffix)) {
                    id = id.substring(0, id.length() - suffix.length());
                }
            }
            id = id.replaceAll("[^A-Za-z0-9._-]", "-");
            return id.replaceAll("^[.]+", "");
        }

        String url() {
            return url;
        }

        String label() {
            if (words > 0) {
                return name + " · " + num(words);
            }
            return size > 0L ? name + " · " + sizeLabel(size) : name;
        }
    }

    private static String sizeLabel(long bytes) {
        if (bytes >= 1024L * 1024L * 1024L) {
            return String.format(Locale.US, "%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0));
        }
        if (bytes >= 1024L * 1024L) {
            return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
        }
        if (bytes >= 1024L) {
            return String.format(Locale.US, "%.0f KB", bytes / 1024.0);
        }
        return bytes + " B";
    }

    private void downloadParts(WordlistEntry entry, File dest, Progress progress) throws Exception {
        long done = 0L;
        try (FileOutputStream out = new FileOutputStream(dest)) {
            for (String name : entry.parts) {
                File part = new File(dest.getParentFile(), "wordlist.part");
                Exception last = null;
                for (int attempt = 0; attempt < 3; attempt++) {
                    try {
                        download(ROCKYOU_BASE + name, part, null);
                        last = null;
                        break;
                    } catch (Exception exc) {
                        last = exc;
                        //noinspection ResultOfMethodCallIgnored
                        part.delete();
                        Thread.sleep(700L * (attempt + 1));
                    }
                }
                if (last != null) {
                    throw last;
                }
                try (InputStream in = new FileInputStream(part)) {
                    byte[] buffer = new byte[128 * 1024];
                    int read;
                    while ((read = in.read(buffer)) > 0) {
                        out.write(buffer, 0, read);
                    }
                }
                done += part.length();
                //noinspection ResultOfMethodCallIgnored
                part.delete();
                if (progress != null) {
                    int value = entry.size > 0L
                            ? (int) Math.min(99L, done * 100L / entry.size) : 0;
                    progress.onProgress(value, done, entry.size);
                }
            }
        }
        verify(dest, entry.sha256);
        if (progress != null) {
            progress.onProgress(100, entry.size > 0L ? entry.size : done,
                    entry.size > 0L ? entry.size : 0L);
        }
    }

    private static void copy(File source, File dest) throws Exception {
        try (InputStream in = new FileInputStream(source);
             OutputStream out = new FileOutputStream(dest)) {
            byte[] buffer = new byte[16 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
        }
    }

    private static void verify(File file, String expected) throws Exception {
        if (expected.isEmpty()) {
            return;
        }
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[128 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
        }
        if (!hex(digest.digest()).equalsIgnoreCase(expected)) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
            throw new IllegalStateException("sha256_mismatch");
        }
    }

    private static void verifyGitBlob(File file, String expected) throws Exception {
        if (expected == null || expected.isEmpty()) {
            return;
        }
        MessageDigest digest = MessageDigest.getInstance("SHA-1");
        digest.update(("blob " + file.length() + "\u0000").getBytes("US-ASCII"));
        try (InputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[128 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
        }
        if (!hex(digest.digest()).equalsIgnoreCase(expected)) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
            throw new IllegalStateException("sha1_mismatch");
        }
    }

    private static File countFile(File list) {
        return new File(list.getParentFile(), list.getName() + ".count");
    }

    private static void writeCount(File list, int words) {
        if (words <= 0) {
            return;
        }
        try (FileOutputStream out = new FileOutputStream(countFile(list))) {
            out.write(Integer.toString(words).getBytes("US-ASCII"));
        } catch (Exception ignored) {
        }
    }

    private static int readCount(File list) {
        File cache = countFile(list);
        if (!cache.isFile() || cache.length() == 0L || cache.length() > 16L) {
            return 0;
        }
        try {
            return Integer.parseInt(readText(cache).trim());
        } catch (Exception ignored) {
            return 0;
        }
    }

    private static String readText(File file) throws Exception {
        try (InputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[16 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return out.toString("UTF-8");
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            out.append(Character.forDigit((value >> 4) & 0xf, 16));
            out.append(Character.forDigit(value & 0xf, 16));
        }
        return out.toString();
    }

    private interface Progress {
        void onProgress(int percent, long done, long total);
    }

    private static void download(String url, File dest, Progress progress) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(20_000);
        conn.setReadTimeout(60_000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "PixieDust");
        try {
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IllegalStateException("HTTP " + code);
            }
            long total = conn.getContentLengthLong();
            try (InputStream in = conn.getInputStream();
                 FileOutputStream out = new FileOutputStream(dest)) {
                byte[] buffer = new byte[128 * 1024];
                long done = 0L;
                int last = -1;
                long lastStep = -1L;
                int read;
                while ((read = in.read(buffer)) > 0) {
                    out.write(buffer, 0, read);
                    done += read;
                    if (progress != null) {
                        int value = total > 0L
                                ? (int) Math.min(100L, done * 100L / total) : 0;
                        long step = total > 0L
                                ? done / (1024L * 1024L) : done / (512L * 1024L);
                        if (value != last || step != lastStep) {
                            last = value;
                            lastStep = step;
                            progress.onProgress(value, done, total);
                        }
                    }
                }
            }
            if (progress != null && total > 0L) {
                progress.onProgress(100, total, total);
            }
        } finally {
            conn.disconnect();
        }
    }

    private static int unpack(File source, File dest) throws Exception {
        try (BufferedInputStream in = new BufferedInputStream(new FileInputStream(source), 128 * 1024)) {
            in.mark(4);
            int b1 = in.read();
            int b2 = in.read();
            int b3 = in.read();
            int b4 = in.read();
            in.reset();
            InputStream body;
            ZipInputStream zip = null;
            if (b1 == 0x1f && b2 == 0x8b) {
                body = new GZIPInputStream(in, 128 * 1024);
            } else if (b1 == 'P' && b2 == 'K') {
                zip = new ZipInputStream(in);
                ZipEntry entry = zip.getNextEntry();
                while (entry != null && entry.isDirectory()) {
                    entry = zip.getNextEntry();
                }
                if (entry == null) {
                    throw new IllegalStateException("empty_zip");
                }
                body = zip;
            } else {
                body = in;
            }
            int lines = 0;
            boolean endedWithNewline = true;
            try (OutputStream out = new FileOutputStream(dest)) {
                byte[] buffer = new byte[128 * 1024];
                int read;
                while ((read = body.read(buffer)) > 0) {
                    out.write(buffer, 0, read);
                    for (int i = 0; i < read; i++) {
                        if (buffer[i] == '\n') {
                            lines++;
                        }
                    }
                    endedWithNewline = buffer[read - 1] == '\n';
                }
            } finally {
                if (zip != null) {
                    zip.closeEntry();
                }
            }
            return endedWithNewline ? lines : lines + 1;
        }
    }

    private void applyWordFile(File file, String label) {
        resetForNewFiles();
        cracker.wordPath = file.getAbsolutePath();
        cracker.wordLabel = label;
        wordTotal = 0;
        int known = readCount(file);
        if (known > 0) {
            wordTotal = known;
            render();
            return;
        }
        render();
        cracker.countWords(cracker.wordPath, cracker.hashPath, total -> {
            wordTotal = total;
            if (total > 0) {
                writeCount(file, total);
            }
            render();
        });
    }

    private void useGenerated(String source, String label) {
        if (SOURCE_SSID.equals(source) && cracker.hashPath.isEmpty()) {
            Ui.toast(this, R.string.crack_source_need_hashes);
            return;
        }
        cracker.clearResult();
        saved = false;
        cracker.celebrated = false;
        cracker.wordPath = source;
        cracker.wordLabel = label;
        wordTotal = 0;
        render();
        cracker.countWords(source, cracker.hashPath, total -> {
            wordTotal = total;
            if (total <= 0) {
                Ui.toast(this, SOURCE_SSID.equals(source)
                        ? R.string.crack_source_ssid_empty
                        : R.string.crack_source_empty);
                cracker.wordPath = "";
                cracker.wordLabel = "";
                wordTotal = 0;
            }
            render();
        });
    }

    private void askMask() {
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setText("?d?d?d?d?d?d?d");
        input.setSelection(input.getText().length());
        input.setHint(R.string.crack_mask_example);
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.crack_mask_title)
                .setMessage(R.string.crack_mask_hint)
                .setView(input)
                .setNegativeButton(R.string.generic_cancel, null)
                .setPositiveButton(R.string.crack_mask_use, (dialog, which) ->
                        useMask(input.getText().toString().trim()))
                .show();
    }

    private void useMask(String mask) {
        if (mask.isEmpty()) {
            Ui.toast(this, R.string.crack_mask_invalid);
            return;
        }
        String source = SOURCE_MASK + mask;
        cracker.clearResult();
        saved = false;
        cracker.celebrated = false;
        cracker.wordPath = source;
        cracker.wordLabel = getString(R.string.crack_source_mask_label, mask);
        wordTotal = 0;
        render();
        cracker.countWords(source, cracker.hashPath, total -> {
            if (total <= 0) {
                Ui.toast(this, R.string.crack_mask_invalid);
                clearWords();
            } else if (total > MAX_MASK_KEYSPACE) {
                Ui.toast(this, getString(R.string.crack_mask_too_big,
                        num(MAX_MASK_KEYSPACE)));
                clearWords();
            } else {
                wordTotal = total;
            }
            render();
        });
    }

    private void clearWords() {
        cracker.wordPath = "";
        cracker.wordLabel = "";
        wordTotal = 0;
    }

    // -------------------------------------------------------------------- run

    private void primaryAction() {
        if (cracker.running) {
            confirmStop();
            return;
        }
        startRun();
    }

    private void startRun() {
        if (cracker.hashPath.isEmpty() || cracker.wordPath.isEmpty() || wordTotal <= 0) {
            return;
        }
        ensureNotificationPermission();
        requestIgnoreBatteryOptimization();
        saved = false;
        cracker.celebrated = false;
        b.liveWord.setText("");
        attachListener();
        AttackService.startCrack(this, cracker.hashPath, cracker.wordPath, wordTotal);
        crackServiceOn = true;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (wordTick != null) {
            main.removeCallbacks(wordTick);
            main.post(wordTick);
        }
        render();
    }

    private void ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
        }
    }

    private void requestIgnoreBatteryOptimization() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null && !pm.isIgnoringBatteryOptimizations(getPackageName())) {
                Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                i.setData(Uri.parse("package:" + getPackageName()));
                startActivity(i);
            }
        } catch (Exception ignored) {
        }
    }

    private void confirmStop() {
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.crack_stop_title)
                .setMessage(R.string.crack_stop_body)
                .setNegativeButton(R.string.crack_stop_no, null)
                .setPositiveButton(R.string.crack_stop, (dialog, which) -> cracker.stop())
                .show();
    }

    private void leave() {
        if (!cracker.running) {
            finish();
            return;
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.crack_leave_title)
                .setMessage(R.string.crack_leave_body)
                .setPositiveButton(R.string.crack_leave_background, (dialog, which) -> finish())
                .setNegativeButton(R.string.crack_stop, (dialog, which) -> {
                    cracker.stop();
                    finish();
                })
                .setNeutralButton(R.string.generic_cancel, null)
                .show();
    }

    private void copyPassword() {
        if (cracker.password.isEmpty()) {
            return;
        }
        Ui.copy(this, cracker.password, R.string.crack_copied);
    }

    private void saveResult() {
        if (cracker.password.isEmpty() || saved) {
            return;
        }
        HistoryStore.Entry entry = new HistoryStore.Entry();
        entry.type = HistoryStore.TYPE_CREDENTIALS;
        entry.ssid = cracker.ssid;
        entry.bssid = cracker.bssid;
        entry.psk = cracker.password;
        entry.path = cracker.hashPath;
        new HistoryStore(this).add(entry);
        saved = true;
        Ui.toast(this, R.string.crack_saved);
        render();
    }

    // ---------------------------------------------------------------- render

    private void render() {
        if (b == null) {
            return;
        }
        boolean hashes = !cracker.hashPath.isEmpty();
        boolean words = !cracker.wordPath.isEmpty();

        if (hashes) {
            b.hashName.setText(cracker.hashLabel.isEmpty()
                    ? getString(R.string.crack_hashes_none) : cracker.hashLabel);
        } else {
            b.hashName.setText(R.string.crack_hashes_none);
        }
        b.hashMeta.setText(!hashes
                ? getString(R.string.crack_hashes_hint)
                : (hashMetaText.isEmpty() ? getString(R.string.crack_importing) : hashMetaText));

        if (words) {
            b.wordName.setText(cracker.wordLabel.isEmpty()
                    ? getString(R.string.crack_words_none) : cracker.wordLabel);
        } else {
            b.wordName.setText(R.string.crack_words_none);
        }
        b.wordMeta.setText(!words
                ? getString(R.string.crack_words_hint)
                : (wordTotal <= 0 ? getString(R.string.crack_importing)
                : getString(R.string.crack_words_meta, num(wordTotal))));

        boolean ready = hashOk && wordTotal > 0 && !importing;
        if (cracker.running) {
            b.btnStart.setEnabled(true);
            b.btnStart.setText(R.string.crack_stop);
            b.btnStart.setIconResource(R.drawable.ic_close);
        } else {
            b.btnStart.setEnabled(ready);
            b.btnStart.setText(R.string.crack_start);
            b.btnStart.setIconResource(R.drawable.ic_play);
        }
        b.rowHashes.setEnabled(!cracker.running && !importing);
        b.rowWords.setEnabled(!cracker.running && !importing);

        renderRun();
        renderResult();
        maybeSheet();

        if (cracker.running) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    private void renderRun() {
        int perMille = cracker.total > 0
                ? (int) Math.min(1000L, 1000L * cracker.tried / cracker.total) : 0;
        b.progress.setProgress(perMille);
        b.pctText.setText(String.format(Locale.US, "%.2f%%", perMille / 10.0));
        b.liveWordLabel.setVisibility(cracker.running ? View.VISIBLE : View.GONE);
        b.liveWord.setVisibility(cracker.running ? View.VISIBLE : View.GONE);

        if (cracker.running) {
            b.speedText.setText(getString(R.string.crack_rate, num((long) cracker.speed)));
            long remaining = cracker.speed > 1f
                    ? (long) ((cracker.total - cracker.tried) / cracker.speed) : -1;
            b.leftText.setText(getString(R.string.crack_left, duration(remaining)));
            b.testedText.setText(getString(R.string.crack_tested,
                    num(cracker.tried), num(cracker.total)));
            return;
        }

        b.speedText.setText("");
        b.leftText.setText("");
        b.liveWord.setText("");
        if (cracker.finished) {
            if (!cracker.error.isEmpty()) {
                b.testedText.setText(runError(cracker.error));
            } else if (cracker.found) {
                b.testedText.setText(getString(R.string.crack_stats_found,
                        num(cracker.tried), duration((long) cracker.seconds)));
            } else if (cracker.cancelled) {
                b.testedText.setText(getString(R.string.crack_stats_stopped,
                        num(cracker.tried), duration((long) cracker.seconds)));
            } else {
                b.testedText.setText(getString(R.string.crack_stats_done,
                        num(cracker.tried), duration((long) cracker.seconds)));
            }
            return;
        }
        if (hashOk && wordTotal > 0) {
            long rate = WpaCracker.engineRate > 0f
                    ? (long) WpaCracker.engineRate : 120L * threads();
            b.testedText.setText(getString(R.string.crack_stats_idle,
                    num(wordTotal), duration(wordTotal / Math.max(1, rate)), num(rate)));
        } else {
            b.testedText.setText(R.string.crack_ready);
        }
    }

    private void renderResult() {
        boolean show = cracker.found && !cracker.password.isEmpty();
        b.resultCard.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) {
            return;
        }
        b.resultValue.setText(cracker.password);
        b.btnSave.setVisibility(saved ? View.GONE : View.VISIBLE);
        String ssid = cracker.ssid.isEmpty() ? getString(R.string.scan_hidden) : cracker.ssid;
        b.resultSub.setText(getString(R.string.crack_result_sub,
                ssid, cracker.bssid, cracker.kind));
    }

    private static String sanitizeWord(String word) {
        if (word == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(Math.min(word.length(), 64));
        for (int i = 0; i < word.length() && out.length() < 64; i++) {
            char c = word.charAt(i);
            out.append(c < 0x20 || c == 0x7f ? ' ' : c);
        }
        return out.toString().trim();
    }

    private void maybeSheet() {
        if (!resumed || cracker.celebrated || !cracker.found || cracker.password.isEmpty()) {
            return;
        }
        cracker.celebrated = true;
        vibrate();

        String ssid = cracker.ssid.isEmpty() ? getString(R.string.scan_hidden) : cracker.ssid;
        String sub = getString(R.string.crack_result_sub, ssid, cracker.bssid, cracker.kind);
        SuccessSheet.show(this,
                getString(R.string.crack_found_title),
                sub,
                Collections.singletonList(new SuccessSheet.Row(
                        getString(R.string.crack_result_label), cracker.password, R.color.green)),
                Arrays.asList(
                        new SuccessSheet.Action(getString(R.string.crack_copy), R.color.indigo,
                                this::copyPassword),
                        new SuccessSheet.Action(getString(R.string.crack_save_history),
                                R.color.green, this::saveResult)));
    }

    private void vibrate() {
        try {
            Vibrator vibrator = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (vibrator == null || !vibrator.hasVibrator()) {
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(
                        160L, VibrationEffect.DEFAULT_AMPLITUDE));
            } else {
                vibrator.vibrate(160L);
            }
        } catch (Exception ignored) {
        }
    }

    // --------------------------------------------------------------- helpers

    private String runError(String code) {
        if ("no_valid_hashes".equals(code)) {
            return getString(R.string.crack_error_no_valid);
        }
        if ("wordlist_unreadable".equals(code)) {
            return getString(R.string.crack_error_wordlist);
        }
        if ("empty_wordlist".equals(code)) {
            return getString(R.string.crack_error_empty);
        }
        if ("mask_too_large".equals(code)) {
            return getString(R.string.crack_mask_too_big, num(MAX_MASK_KEYSPACE));
        }
        return code;
    }

    private static int threads() {
        int cores = Runtime.getRuntime().availableProcessors();
        return Math.max(1, Math.min(8, cores));
    }

    private static String num(long value) {
        return String.format(Locale.US, "%,d", value);
    }

    private static String duration(long seconds) {
        if (seconds < 0) {
            return "--";
        }
        long hours = seconds / 3600;
        long minutes = (seconds % 3600) / 60;
        long rest = seconds % 60;
        if (hours > 0) {
            return hours + "h " + minutes + "m";
        }
        if (minutes > 0) {
            return minutes + "m " + rest + "s";
        }
        return rest + "s";
    }
}
