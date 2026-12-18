package com.techgo.demo;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.UUID;
import java.io.ByteArrayOutputStream;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends Activity {
    private static final String APP_URL = "https://adityapshenoy.github.io/techgo-phone/";
    private static final String APP_HOST = "adityapshenoy.github.io";
    private static final UUID SERVICE = UUID.fromString("7a2b0001-4c6d-4e8f-9a10-1234567890ab");
    private static final UUID UPDATE = UUID.fromString("7a2b0002-4c6d-4e8f-9a10-1234567890ab");
    private static final UUID ZOOM = UUID.fromString("7a2b0003-4c6d-4e8f-9a10-1234567890ab");
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final int REQUEST_BLE = 11;
    private static final int REQUEST_GEO = 12;
    private static final int REQUEST_ENABLE_BLUETOOTH = 13;
    private static final long SCAN_TIMEOUT_MS = 15000;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ArrayDeque<PendingWrite> writes = new ArrayDeque<>();
    private WebView webView;
    private BluetoothAdapter bluetoothAdapter;
    private BluetoothLeScanner scanner;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic updateCharacteristic;
    private BluetoothGattCharacteristic zoomCharacteristic;
    private boolean writeInFlight;
    private final AtomicBoolean frameCaptureBusy = new AtomicBoolean(false);
    private int nextFrameId;
    private GeolocationPermissions.Callback pendingGeoCallback;
    private String pendingGeoOrigin;

    private static final class PendingWrite {
        final String id;
        final byte[] bytes;
        final boolean releasesFrameCapture;
        PendingWrite(String id, byte[] bytes) { this(id, bytes, false); }
        PendingWrite(String id, byte[] bytes, boolean releasesFrameCapture) {
            this.id = id; this.bytes = bytes; this.releasesFrameCapture = releasesFrameCapture;
        }
    }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        BluetoothManager manager = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        bluetoothAdapter = manager == null ? null : manager.getAdapter();

        webView = new WebView(this);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setGeolocationEnabled(true);
        settings.setLoadsImagesAutomatically(true);
        webView.addJavascriptInterface(new TechGoBridge(), "TechGoNative");
        webView.setWebViewClient(new AppWebViewClient());
        webView.setWebChromeClient(new AppChromeClient());
        setContentView(webView);
        webView.loadUrl(APP_URL);
    }

    private final class AppWebViewClient extends WebViewClient {
        @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            Uri uri = request.getUrl();
            if ("https".equalsIgnoreCase(uri.getScheme()) && APP_HOST.equalsIgnoreCase(uri.getHost())) return false;
            try { startActivity(new Intent(Intent.ACTION_VIEW, uri)); } catch (Exception ignored) { }
            return true;
        }
    }

    private final class AppChromeClient extends WebChromeClient {
        @Override public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
            if (hasLocationPermission()) {
                callback.invoke(origin, true, true);
                return;
            }
            pendingGeoOrigin = origin;
            pendingGeoCallback = callback;
            requestPermissions(new String[]{Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.ACCESS_FINE_LOCATION}, REQUEST_GEO);
        }
    }

    private final class TechGoBridge {
        @JavascriptInterface public void connect() {
            runOnUiThread(MainActivity.this::ensureBluetoothPermissionsThenScan);
        }

        @JavascriptInterface public void write(String id, String base64) {
            final byte[] data;
            try { data = Base64.decode(base64, Base64.DEFAULT); }
            catch (IllegalArgumentException error) {
                notifyWrite(id, false, "Invalid packet data");
                return;
            }
            runOnUiThread(() -> enqueueWrite(new PendingWrite(id, data)));
        }

        @JavascriptInterface public void captureMapFrame(float left, float top, float width, float height, float cssWidth, float cssHeight) {
            if (!frameCaptureBusy.compareAndSet(false, true)) return;
            runOnUiThread(() -> captureAndSendMapFrame(left, top, width, height, cssWidth, cssHeight));
        }
    }

    private void ensureBluetoothPermissionsThenScan() {
        if (bluetoothAdapter == null) {
            notifyConnection(false, "This phone has no Bluetooth LE support");
            return;
        }
        String[] permissions = Build.VERSION.SDK_INT >= 31
                ? new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT}
                : new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
        for (String permission : permissions) {
            if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(permissions, REQUEST_BLE);
                return;
            }
        }
        if (!bluetoothAdapter.isEnabled()) {
            try { startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQUEST_ENABLE_BLUETOOTH); }
            catch (SecurityException error) { notifyConnection(false, "Allow Bluetooth access, then try again"); }
            return;
        }
        beginScan();
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_ENABLE_BLUETOOTH) {
            if (resultCode == RESULT_OK) beginScan();
            else notifyConnection(false, "Turn on Bluetooth to connect to TechGo");
        }
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_BLE) {
            boolean granted = grantResults.length > 0;
            for (int result : grantResults) granted &= result == PackageManager.PERMISSION_GRANTED;
            if (granted) ensureBluetoothPermissionsThenScan();
            else notifyConnection(false, "Allow nearby-device access to find TechGo");
        } else if (requestCode == REQUEST_GEO) {
            boolean granted = hasLocationPermission();
            if (pendingGeoCallback != null) pendingGeoCallback.invoke(pendingGeoOrigin, granted, true);
            pendingGeoCallback = null;
            pendingGeoOrigin = null;
        }
    }

    private boolean hasLocationPermission() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private void beginScan() {
        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled()) {
            notifyConnection(false, "Turn on Bluetooth, then try again");
            return;
        }
        scanner = bluetoothAdapter.getBluetoothLeScanner();
        if (scanner == null) {
            notifyConnection(false, "Bluetooth scanning is unavailable");
            return;
        }
        notifyConnection(false, "Looking for TechGo…");
        try {
            ScanFilter filter = new ScanFilter.Builder().setServiceUuid(new android.os.ParcelUuid(SERVICE)).build();
            ScanSettings settings = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
            scanner.startScan(Collections.singletonList(filter), settings, scanCallback);
        } catch (SecurityException error) {
            notifyConnection(false, "Allow Bluetooth access and try again");
            return;
        }
        handler.postDelayed(() -> {
            stopScan();
            if (gatt == null || updateCharacteristic == null) notifyConnection(false, "TechGo not found · check power and retry");
        }, SCAN_TIMEOUT_MS);
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override public void onScanResult(int callbackType, ScanResult result) {
            String name = result.getScanRecord() == null ? null : result.getScanRecord().getDeviceName();
            if (!"TechGo".equals(name)) return;
            stopScan();
            notifyConnection(false, "Found TechGo · connecting…");
            try {
                BluetoothDevice device = result.getDevice();
                gatt = Build.VERSION.SDK_INT >= 23
                        ? device.connectGatt(MainActivity.this, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
                        : device.connectGatt(MainActivity.this, false, gattCallback);
            } catch (SecurityException error) {
                notifyConnection(false, "Allow Bluetooth access and try again");
            }
        }
    };

    private void stopScan() {
        if (scanner != null) {
            try { scanner.stopScan(scanCallback); } catch (SecurityException ignored) { }
            scanner = null;
        }
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt bluetoothGatt, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                try { if (!bluetoothGatt.requestMtu(247)) bluetoothGatt.discoverServices(); }
                catch (SecurityException error) { notifyConnection(false, "Bluetooth permission was removed"); }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                updateCharacteristic = null;
                zoomCharacteristic = null;
                synchronized (writes) { writes.clear(); writeInFlight = false; }
                frameCaptureBusy.set(false);
                if (gatt == bluetoothGatt) gatt = null;
                notifyDisconnected();
                bluetoothGatt.close();
            } else if (status != BluetoothGatt.GATT_SUCCESS) {
                notifyConnection(false, "Bluetooth connection failed · try again");
            }
        }

        @Override public void onMtuChanged(BluetoothGatt bluetoothGatt, int mtu, int status) {
            try { bluetoothGatt.discoverServices(); }
            catch (SecurityException error) { notifyConnection(false, "Bluetooth permission was removed"); }
        }

        @Override public void onServicesDiscovered(BluetoothGatt bluetoothGatt, int status) {
            BluetoothGattService service = bluetoothGatt.getService(SERVICE);
            updateCharacteristic = status == BluetoothGatt.GATT_SUCCESS && service != null
                    ? service.getCharacteristic(UPDATE) : null;
            zoomCharacteristic = status == BluetoothGatt.GATT_SUCCESS && service != null
                    ? service.getCharacteristic(ZOOM) : null;
            if (updateCharacteristic == null) notifyConnection(false, "TechGo navigation service was not found");
            else if (zoomCharacteristic == null) notifyConnection(true, "Connected to TechGo");
            else {
                try {
                    bluetoothGatt.setCharacteristicNotification(zoomCharacteristic, true);
                    BluetoothGattDescriptor descriptor = zoomCharacteristic.getDescriptor(CCCD);
                    if (descriptor == null) notifyConnection(true, "Connected to TechGo");
                    else if (Build.VERSION.SDK_INT >= 33) {
                        if (bluetoothGatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) != BluetoothGatt.GATT_SUCCESS)
                            notifyConnection(true, "Connected to TechGo");
                    } else {
                        descriptor.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                        if (!bluetoothGatt.writeDescriptor(descriptor)) notifyConnection(true, "Connected to TechGo");
                    }
                } catch (SecurityException error) { notifyConnection(true, "Connected to TechGo"); }
            }
        }

        @Override public void onDescriptorWrite(BluetoothGatt bluetoothGatt, BluetoothGattDescriptor descriptor, int status) {
            if (CCCD.equals(descriptor.getUuid())) notifyConnection(true, "Connected to TechGo");
        }

        @Override public void onCharacteristicChanged(BluetoothGatt bluetoothGatt,
                BluetoothGattCharacteristic characteristic) {
            if (ZOOM.equals(characteristic.getUuid())) {
                byte[] value = characteristic.getValue();
                if (value != null && value.length > 0) notifyZoom(value[0] & 0xff);
            }
        }

        @Override public void onCharacteristicChanged(BluetoothGatt bluetoothGatt,
                BluetoothGattCharacteristic characteristic, byte[] value) {
            if (ZOOM.equals(characteristic.getUuid()) && value != null && value.length > 0)
                notifyZoom(value[0] & 0xff);
        }

        @Override public void onCharacteristicWrite(BluetoothGatt bluetoothGatt,
                BluetoothGattCharacteristic characteristic, int status) {
            PendingWrite completed;
            synchronized (writes) {
                completed = writes.pollFirst();
                writeInFlight = false;
            }
            if (completed != null) notifyWrite(completed.id, status == BluetoothGatt.GATT_SUCCESS,
                    status == BluetoothGatt.GATT_SUCCESS ? "" : "Bluetooth write failed");
            if (completed != null && completed.releasesFrameCapture) frameCaptureBusy.set(false);
            runOnUiThread(MainActivity.this::writeNext);
        }
    };

    private void enqueueWrite(PendingWrite write) {
        if (gatt == null || updateCharacteristic == null) {
            notifyWrite(write.id, false, "Connect to TechGo first");
            return;
        }
        synchronized (writes) { writes.addLast(write); }
        writeNext();
    }

    private void captureAndSendMapFrame(float left, float top, float width, float height, float cssWidth, float cssHeight) {
        boolean queuedCompleteFrame = false;
        try {
            if (webView == null || gatt == null || updateCharacteristic == null || width <= 0 || height <= 0) return;
            int viewWidth = webView.getWidth(), viewHeight = webView.getHeight();
            if (viewWidth <= 0 || viewHeight <= 0) return;
            Bitmap page = Bitmap.createBitmap(viewWidth, viewHeight, Bitmap.Config.RGB_565);
            webView.draw(new Canvas(page));
            float sx = viewWidth / Math.max(1f, cssWidth);
            float sy = viewHeight / Math.max(1f, cssHeight);
            int side = Math.max(1, Math.round(Math.min(width * sx, height * sy)));
            int cx = Math.round((left + width / 2f) * sx), cy = Math.round((top + height / 2f) * sy);
            int x = Math.max(0, Math.min(viewWidth - side, cx - side / 2));
            int y = Math.max(0, Math.min(viewHeight - side, cy - side / 2));
            side = Math.min(side, Math.min(viewWidth - x, viewHeight - y));
            Bitmap crop = Bitmap.createBitmap(page, x, y, side, side);
            page.recycle();
            Bitmap small = Bitmap.createScaledBitmap(crop, 240, 240, true);
            crop.recycle();
            ByteArrayOutputStream output = new ByteArrayOutputStream(12000);
            small.compress(Bitmap.CompressFormat.JPEG, 48, output);
            small.recycle();
            byte[] jpeg = output.toByteArray();
            if (jpeg.length == 0 || jpeg.length > 24000) return;
            final int frame = ++nextFrameId;
            final int payloadSize = 220;
            for (int offset = 0; offset < jpeg.length; offset += payloadSize) {
                int count = Math.min(payloadSize, jpeg.length - offset);
                byte[] packet = new byte[count + 5];
                packet[0] = 4;
                packet[1] = (byte) (jpeg.length & 0xff);
                packet[2] = (byte) ((jpeg.length >>> 8) & 0xff);
                packet[3] = (byte) (offset & 0xff);
                packet[4] = (byte) ((offset >>> 8) & 0xff);
                System.arraycopy(jpeg, offset, packet, 5, count);
                boolean last = offset + count == jpeg.length;
                enqueueWrite(new PendingWrite("frame-" + frame + "-" + offset, packet, last));
            }
            queuedCompleteFrame = true;
        } catch (Exception ignored) {
        } finally {
            if (!queuedCompleteFrame) frameCaptureBusy.set(false);
        }
    }

    private void writeNext() {
        if (writeInFlight || gatt == null || updateCharacteristic == null) return;
        PendingWrite next;
        synchronized (writes) {
            next = writes.peekFirst();
            if (next == null) return;
            writeInFlight = true;
        }
        try {
            boolean started;
            if (Build.VERSION.SDK_INT >= 33) {
                int result = gatt.writeCharacteristic(updateCharacteristic, next.bytes,
                        BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                started = result == BluetoothGatt.GATT_SUCCESS;
            } else {
                updateCharacteristic.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                updateCharacteristic.setValue(next.bytes);
                started = gatt.writeCharacteristic(updateCharacteristic);
            }
            if (!started) finishFailedWrite("Bluetooth write could not start");
        } catch (SecurityException error) {
            finishFailedWrite("Bluetooth permission was removed");
        }
    }

    private void finishFailedWrite(String message) {
        PendingWrite failed;
        synchronized (writes) {
            failed = writes.pollFirst();
            writeInFlight = false;
        }
        if (failed != null) notifyWrite(failed.id, false, message);
        if (failed != null && failed.releasesFrameCapture) frameCaptureBusy.set(false);
        writeNext();
    }

    private void notifyConnection(boolean connected, String message) {
        String quoted = JSONObject.quote(message);
        runOnUiThread(() -> evaluate("window.techGoNativeConnected(" + connected + ", " + quoted + ")"));
    }

    private void notifyDisconnected() {
        runOnUiThread(() -> evaluate("window.techGoNativeDisconnected()"));
    }

    private void notifyZoom(int command) {
        runOnUiThread(() -> evaluate("window.techGoNativeZoom(" + command + ")"));
    }

    private void notifyWrite(String id, boolean success, String message) {
        String safeId = JSONObject.quote(id);
        String safeMessage = JSONObject.quote(message);
        runOnUiThread(() -> evaluate("window.techGoNativeWriteResult(" + safeId + ", " + success + ", " + safeMessage + ")"));
    }

    private void evaluate(String script) {
        if (webView != null) webView.evaluateJavascript(script, null);
    }

    @Override public void onBackPressed() {
        if (webView != null && webView.canGoBack()) webView.goBack();
        else super.onBackPressed();
    }

    @Override protected void onDestroy() {
        stopScan();
        if (gatt != null) { gatt.close(); gatt = null; }
        if (webView != null) {
            webView.removeJavascriptInterface("TechGoNative");
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
