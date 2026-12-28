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

        @JavascriptInterface public void printRaster(String base64, int width, int height) {
            worker.execute(() -> {
                try {
                    if (socket == null || !socket.isConnected()) throw new IllegalStateException("Printer is not connected");
                    if (width <= 0 || width % 8 != 0 || width > 576 || height <= 0 || height > 12000)
                        throw new IllegalArgumentException("Unsupported image dimensions");
                    byte[] raster = Base64.decode(base64, Base64.DEFAULT);
                    int rowBytes = width / 8;
                    if (raster.length != rowBytes * height) throw new IllegalArgumentException("Image data length mismatch");

                    OutputStream out = socket.getOutputStream();
                    InputStream in = socket.getInputStream();
                    out.write(new byte[]{0x1B, 0x40});
                    out.flush();

                    // Send independent 64-row raster bands instead of one very tall
                    // GS v 0 job. This creates safe command boundaries where we can
                    // ask the SRP-350plusIII for real-time status without inserting
                    // status bytes into the middle of raster image data.
                    final int bandRows = 64;
                    int missingStatusReplies = 0;
                    for (int firstRow = 0; firstRow < height; firstRow += bandRows) {
                        int rows = Math.min(bandRows, height - firstRow);
                        int bandLength = rowBytes * rows;
                        byte[] header = new byte[]{0x1D, 0x76, 0x30, 0x00,
                            (byte)(rowBytes & 0xff), (byte)((rowBytes >> 8) & 0xff),
                            (byte)(rows & 0xff), (byte)((rows >> 8) & 0xff)};
                        out.write(header);
                        int offset = firstRow * rowBytes;
                        out.write(raster, offset, bandLength);
                        out.flush();

                        // DLE EOT 1 returns one status byte. Bit 3 indicates
                        // that the printer is offline. Some Bluetooth interfaces
                        // do not return status bytes, so a missing reply is logged
                        // but does not abort an otherwise valid print.
                        out.write(new byte[]{0x10, 0x04, 0x01});
                        out.flush();
                        int status = readStatusByte(in, 300);
                        if (status < 0) {
                            missingStatusReplies++;
                            try { Thread.sleep(60); } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException("Print interrupted");
                            }
                        } else if ((status & 0x08) != 0) {
                            throw new IllegalStateException("Printer reports it is offline (status 0x"
                                + Integer.toHexString(status) + ")");
                        }
                    }

                    out.write(new byte[]{0x1B, 0x64, 0x04});
                    out.flush();
                    String detail = missingStatusReplies == 0
                        ? "Printed: card sent to BIXOLON; printer status confirmed."
                        : "Printed: card sent in small sections. Printer did not return "
                            + missingStatusReplies + " status replies.";
                    js("onAndroidPrintComplete(true, '" + escape(detail) + "');");
                } catch (Exception e) {
                    js("onAndroidPrintComplete(false, 'Print failed: " + escape(e.getMessage()) + "');");
                }
            });
        }

        private int readStatusByte(InputStream in, long timeoutMs) throws Exception {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                if (in.available() > 0) return in.read() & 0xff;
                try { Thread.sleep(10); } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Print interrupted");
                }
            }
            return -1;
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