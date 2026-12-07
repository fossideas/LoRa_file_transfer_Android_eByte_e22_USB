package com.example.loratransfer;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.provider.OpenableColumns;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ProgressBar;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.example.loratransfer.proto.FileReceiver;
import com.example.loratransfer.proto.FileSender;
import com.example.loratransfer.proto.Frame;
import com.example.loratransfer.proto.FrameParser;
import com.example.loratransfer.proto.LoraLink;
import com.example.loratransfer.proto.Protocol;
import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;
import com.hoho.android.usbserial.util.SerialInputOutputManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class MainActivity extends AppCompatActivity implements SerialInputOutputManager.Listener {

    private static final String ACTION_GRANT_USB = "com.example.loratransfer.GRANT_USB";

    private TextView status, progressText, log;
    private Button btnConnect, btnAction, btnCancel;
    private ProgressBar progress;
    private RadioGroup mode;
    private ScrollView logScroll;

    private UsbManager usbManager;
    private UsbSerialPort port;
    private SerialInputOutputManager io;
    private LoraLink link;
    private boolean permissionRequested = false;

    private volatile FileSender sender;
    private volatile FileReceiver receiver;

    private final FrameParser parser = new FrameParser(new FrameParser.Listener() {
        @Override
        public void onFrame(Frame f) {
            FileSender s = sender;
            FileReceiver r = receiver;
            if (s != null) s.onFrame(f);
            if (r != null) r.onFrame(f);
        }
    });

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (ACTION_GRANT_USB.equals(intent.getAction())) {
                permissionRequested = false;
                if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) connect();
                else setStatus("USB permission denied");
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(intent.getAction())) {
                disconnect("USB device removed");
            }
        }
    };

    private final ActivityResultLauncher<String[]> pickFile =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), this::onFilePicked);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);

        status = findViewById(R.id.status);
        progressText = findViewById(R.id.progressText);
        log = findViewById(R.id.log);
        logScroll = findViewById(R.id.logScroll);
        btnConnect = findViewById(R.id.btnConnect);
        btnAction = findViewById(R.id.btnAction);
        btnCancel = findViewById(R.id.btnCancel);
        progress = findViewById(R.id.progress);
        mode = findViewById(R.id.mode);

        IntentFilter filter = new IntentFilter(ACTION_GRANT_USB);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        ContextCompat.registerReceiver(this, usbReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED);

        btnConnect.setOnClickListener(v -> {
            if (port == null) connect(); else disconnect("Disconnected");
        });
        mode.setOnCheckedChangeListener((g, id) -> updateUi());
        btnAction.setOnClickListener(v -> onActionClicked());
        btnCancel.setOnClickListener(v -> cancelAll());
        updateUi();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction()) && port == null) connect();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        unregisterReceiver(usbReceiver);
        cancelAll();
        disconnect(null);
    }

    // ------------------------------------------------------------------------------------ USB

    private void connect() {
        List<UsbSerialDriver> drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager);
        if (drivers.isEmpty()) {
            setStatus("No USB serial device found");
            return;
        }
        UsbSerialDriver driver = drivers.get(0);
        UsbDevice device = driver.getDevice();
        UsbDeviceConnection conn = usbManager.openDevice(device);
        if (conn == null) {
            if (!usbManager.hasPermission(device) && !permissionRequested) {
                permissionRequested = true;
                Intent i = new Intent(ACTION_GRANT_USB);
                i.setPackage(getPackageName());
                PendingIntent pi = PendingIntent.getBroadcast(this, 0, i, PendingIntent.FLAG_MUTABLE);
                usbManager.requestPermission(device, pi);
            } else {
                setStatus("Cannot open USB device");
            }
            return;
        }
        try {
            port = driver.getPorts().get(0);
            port.open(conn);
            port.setParameters(Protocol.BAUD_RATE, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE);
            io = new SerialInputOutputManager(port, this);
            io.start();
            link = new LoraLink(io::writeAsync);
            setStatus(String.format(Locale.US, "Connected: %04x:%04x @ %d 8N1, cap %d bit/s",
                    device.getVendorId(), device.getProductId(), Protocol.BAUD_RATE, Protocol.MAX_BPS));
            btnConnect.setText("Disconnect");
        } catch (Exception e) {
            setStatus("Connect failed: " + e.getMessage());
            disconnect(null);
        }
        updateUi();
    }

    private void disconnect(String msg) {
        cancelAll();
        if (io != null) { io.stop(); io = null; }
        if (link != null) { link.close(); link = null; }
        if (port != null) {
            try { port.close(); } catch (Exception ignored) { }
            port = null;
        }
        if (msg != null) setStatus(msg);
        runOnUiThread(() -> {
            btnConnect.setText("Connect USB (9600 8N1)");
            updateUi();
        });
    }

    @Override
    public void onNewData(byte[] data) {
        parser.feed(data); // USB read thread; the parser only queues work
    }

    @Override
    public void onRunError(Exception e) {
        runOnUiThread(() -> disconnect("USB error: " + e.getMessage()));
    }

    // ------------------------------------------------------------------------------------ actions

    private boolean receiveMode() {
        return mode.getCheckedRadioButtonId() == R.id.modeReceive;
    }

    private boolean busy() {
        return sender != null || receiver != null;
    }

    private void updateUi() {
        boolean connected = port != null;
        boolean b = busy();
        btnAction.setEnabled(connected && (!b || receiveMode()));
        btnCancel.setEnabled(b);
        mode.setEnabled(!b);
        for (int i = 0; i < mode.getChildCount(); i++) mode.getChildAt(i).setEnabled(!b);
        if (receiveMode()) btnAction.setText(receiver != null ? "Receiving... (tap Cancel to stop)" : "Start receiving");
        else btnAction.setText("Choose file and send");
        if (receiveMode() && receiver != null) btnAction.setEnabled(false);
    }

    private void onActionClicked() {
        if (link == null) return;
        if (receiveMode()) startReceiving();
        else pickFile.launch(new String[]{"*/*"});
    }

    private void startReceiving() {
        File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        receiver = new FileReceiver(link, dir, new FileReceiver.Listener() {
            @Override public void onLog(String msg) { appendLog(msg); }
            @Override public void onProgress(String fileName, int got, int total) {
                showProgress(got, total, fileName);
            }
            @Override public void onFileReceived(File file) {
                appendLog("SAVED: " + file.getAbsolutePath());
                runOnUiThread(() -> Toast.makeText(MainActivity.this, "Saved " + file.getName(), Toast.LENGTH_LONG).show());
            }
            @Override public void onError(String message) { appendLog("ERROR: " + message); }
        });
        appendLog("Waiting for a file, saving into " + dir);
        updateUi();
    }

    private void onFilePicked(Uri uri) {
        if (uri == null || link == null) return;
        final String name = queryName(uri);
        appendLog("Preparing " + name + " ...");
        final LoraLink l = link;
        new Thread(() -> {
            try {
                File tmp = new File(getCacheDir(), "outgoing.bin");
                try (InputStream in = getContentResolver().openInputStream(uri);
                     OutputStream out = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                FileSender s = new FileSender(l, tmp, name, new FileSender.Listener() {
                    @Override public void onLog(String msg) { appendLog(msg); }
                    @Override public void onProgress(int acked, int total) { showProgress(acked, total, name); }
                    @Override public void onFinished(boolean success, String message) {
                        appendLog((success ? "OK: " : "FAILED: ") + message);
                        sender = null;
                        runOnUiThread(MainActivity.this::updateUi);
                    }
                });
                sender = s;
                runOnUiThread(this::updateUi);
                s.start();
            } catch (Exception e) {
                appendLog("Cannot read file: " + e);
            }
        }, "prepare").start();
    }

    private void cancelAll() {
        FileSender s = sender;
        FileReceiver r = receiver;
        sender = null;
        receiver = null;
        if (s != null) s.cancel();
        if (r != null) r.close();
        runOnUiThread(this::updateUi);
    }

    private String queryName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (i >= 0) return c.getString(i);
            }
        } catch (Exception ignored) { }
        String p = uri.getLastPathSegment();
        return p != null ? p : "file.bin";
    }

    // ------------------------------------------------------------------------------------ UI helpers

    private void setStatus(String s) {
        runOnUiThread(() -> status.setText(s));
        appendLog(s);
    }

    private void showProgress(int done, int total, String name) {
        runOnUiThread(() -> {
            progress.setProgress(total == 0 ? 0 : done * 100 / total);
            progressText.setText(name + ": " + done + " / " + total + " packets");
        });
    }

    private final SimpleDateFormat ts = new SimpleDateFormat("HH:mm:ss", Locale.US);

    private void appendLog(String msg) {
        final String line = ts.format(new Date()) + " " + msg + "\n";
        runOnUiThread(() -> {
            log.append(line);
            if (log.length() > 20000) log.setText(log.getText().subSequence(10000, log.length()));
            logScroll.post(() -> logScroll.fullScroll(ScrollView.FOCUS_DOWN));
        });
    }
}
