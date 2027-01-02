package com.formerimmortal.momirbixolon;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.io.OutputStream;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final int REQUEST_BT = 41;
    private static final UUID SPP = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private BluetoothSocket socket;
    private WebView web;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.getSettings().setAllowFileAccess(true);
        web.getSettings().setAllowUniversalAccessFromFileURLs(true);
        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient());
        web.addJavascriptInterface(new PrinterBridge(), "AndroidPrinter");
        setContentView(web);
        web.loadUrl("file:///android_asset/www/index.html");
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, REQUEST_BT);
    }

    private void js(String script) {
        runOnUiThread(() -> { if (web != null) web.evaluateJavascript(script, null); });
    }

    private class PrinterBridge {
        @JavascriptInterface public String getCardDatabase() {
            try (InputStream in = getAssets().open("www/creatures.json");
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[16384];
                int count;
                while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
                return out.toString("UTF-8");
            } catch (Exception e) {
                return "{}";
            }
        }

        @JavascriptInterface public String getPairedPrinters() {
            try {
                BluetoothAdapter a = BluetoothAdapter.getDefaultAdapter();
                if (a == null || !a.isEnabled()) return "[]";
                Set<BluetoothDevice> paired = a.getBondedDevices();
                StringBuilder out = new StringBuilder("[");
                boolean first = true;
                for (BluetoothDevice d : paired) {
                    if (!first) out.append(",");
                    first = false;
                    out.append("{\"name\":\"").append(escape(d.getName())).append("\",\"address\":\"").append(d.getAddress()).append("\"}");
                }
                return out.append("]").toString();
            } catch (Exception e) { return "[]"; }
        }

        @JavascriptInterface public void connect(String address) {
            worker.execute(() -> {
                try {
                    BluetoothAdapter a = BluetoothAdapter.getDefaultAdapter();
                    BluetoothDevice d = a.getRemoteDevice(address);
                    if (socket != null) try { socket.close(); } catch (Exception ignored) {}
                    BluetoothSocket candidate = d.createRfcommSocketToServiceRecord(SPP);
                    candidate.connect();
                    socket = candidate;
                    js("onAndroidPrinterConnected(true, 'Connected to " + escape(d.getName()) + ".');");
                } catch (Exception e) {
                    socket = null;
                    js("onAndroidPrinterConnected(false, 'Connection failed: " + escape(e.getMessage()) + "');");
                }
            });
        }

        @JavascriptInterface public boolean isConnected() {
            return socket != null && socket.isConnected();
        }

        @JavascriptInterface public void printRaster(String base64, int width, int height) {
            worker.execute(() -> {
                try {
                    if (socket == null || !socket.isConnected())
                        throw new IllegalStateException("Printer is not connected");
                    if (width <= 0 || width % 8 != 0 || width > 576 || height <= 0 || height > 12000)
                        throw new IllegalArgumentException("Unsupported image dimensions");
                    byte[] raster = Base64.decode(base64, Base64.DEFAULT);
                    int rowBytes = width / 8;
                    if (raster.length != rowBytes * height) throw new IllegalArgumentException("Image data length mismatch");

                    OutputStream out = socket.getOutputStream();
                    // Notify the WebView immediately so the persistent progress panel appears.
                    js("onAndroidPrintProgress(0, " + raster.length + ");");
                    // GS v 0 accepts up to 4095 raster rows per command. Use the largest
                    // legal band so normal card images fit in one command;
                    // this avoids sending a second raster header while the
                    // printer may still be processing the first band.
                    // Keep each raster command below the printer's 4 KB receive-buffer size.
                    // At 72 bytes per row, 48 rows = 3456 bytes of image data.
                    final int maxBandRows = 48;
                    final int chunkSize = 256;
                    out.write(new byte[]{0x1B, 0x40});
                    int bands = (height + maxBandRows - 1) / maxBandRows;
                    int lastReported = 0;
                    for (int band = 0; band < bands; band++) {
                        int startRow = band * maxBandRows;
                        int bandRows = Math.min(maxBandRows, height - startRow);
                        byte[] header = new byte[]{0x1D, 0x76, 0x30, 0x00,
                            (byte)(rowBytes & 0xff), (byte)((rowBytes >> 8) & 0xff),
                            (byte)(bandRows & 0xff), (byte)((bandRows >> 8) & 0xff)};
                        out.write(header);
                        int offset = startRow * rowBytes;
                        int bandLength = bandRows * rowBytes;
                        int bandEnd = offset + bandLength;
                        for (int pos = offset; pos < bandEnd; pos += chunkSize) {
                            int count = Math.min(chunkSize, bandEnd - pos);
                            out.write(raster, pos, count);
                            out.flush();
                            int sent = pos + count;
                            if (sent - lastReported >= 16384 || sent == raster.length) {
                                lastReported = sent;
                                js("onAndroidPrintProgress(" + sent + ", " + raster.length + ");");
                            }
                            if (pos + count < bandEnd) {
                                try { Thread.sleep(80); } catch (InterruptedException interrupted) {
                                    Thread.currentThread().interrupt();
                                    throw new IllegalStateException("Print interrupted");
                                }
                            }
                        }
                        // Allow the printer to finish the current raster command
                        // before the next command (required in standard mode).
                        if (band + 1 < bands) {
                            try { Thread.sleep(150); } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException("Print interrupted");
                            }
                        }
                    }
                    out.write(new byte[]{0x1B, 0x64, 0x04});
                    out.flush();
                    js("onAndroidPrintComplete(true, 'Transfer finished: " + width + "x" + height + " px, " + raster.length + " bytes. The printer does not confirm physical completion.');");
                } catch (Exception e) {
                    String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    // Discard a failed SPP socket; isConnected() can remain true
                    // even when the output pipe is no longer usable.
                    BluetoothSocket failed = socket;
                    socket = null;
                    if (failed != null) try { failed.close(); } catch (Exception ignored) {}
                    js("onAndroidPrintComplete(false, 'Transfer failed; connection reset. " + escape(reason) + " Please reconnect before printing again.', false);");
                }
            });
        }
    }

    private static String escape(String value) {
        if (value == null) return "Unknown error";
        return value.replace("\\", "\\\\").replace("'", "\\'").replace("\n", " ").replace("\r", " ");
    }

    @Override public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack(); else super.onBackPressed();
    }
    @Override protected void onDestroy() {
        super.onDestroy();
        worker.execute(() -> { if (socket != null) try { socket.close(); } catch (Exception ignored) {} });
        worker.shutdown();
        if (web != null) web.destroy();
    }
}