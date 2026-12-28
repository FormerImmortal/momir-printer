package com.formerimmortal.momirbixolon;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final int REQUEST_BLUETOOTH_CONNECT = 41;
    private static final UUID SPP_UUID =
            UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ArrayList<BluetoothDevice> devices = new ArrayList<>();
    private BluetoothSocket socket;
    private Spinner printerPicker;
    private TextView status;
    private Button connectButton;
    private Button printButton;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildScreen();
        if (hasBluetoothPermission()) {
            loadPairedPrinters();
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT},
                    REQUEST_BLUETOOTH_CONNECT);
        }
    }

    private void buildScreen() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(28, 36, 28, 28);

        TextView heading = new TextView(this);
        heading.setText("Momir + BIXOLON");
        heading.setTextSize(26);
        root.addView(heading);

        TextView instructions = new TextView(this);
        instructions.setText("Bluetooth Classic connection test\nChoose a printer already paired in Android Settings.");
        instructions.setTextSize(16);
        instructions.setPadding(0, 18, 0, 18);
        root.addView(instructions);

        printerPicker = new Spinner(this);
        root.addView(printerPicker);

        connectButton = new Button(this);
        connectButton.setText("Connect to printer");
        root.addView(connectButton);

        printButton = new Button(this);
        printButton.setText("Print test receipt");
        printButton.setEnabled(false);
        root.addView(printButton);

        status = new TextView(this);
        status.setTextSize(15);
        status.setPadding(0, 24, 0, 0);
        status.setText("Waiting for Bluetooth permission…");
        root.addView(status);

        connectButton.setOnClickListener(v -> connectSelectedPrinter());
        printButton.setOnClickListener(v -> printTestReceipt());
        setContentView(root);
    }

    private boolean hasBluetoothPermission() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                        == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_BLUETOOTH_CONNECT) {
            if (grantResults.length > 0 &&
                    grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                loadPairedPrinters();
            } else {
                setStatus("Bluetooth permission is required to see paired printers.");
            }
        }
    }

    private void loadPairedPrinters() {
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) {
                setStatus("This device does not have Bluetooth.");
                return;
            }
            if (!adapter.isEnabled()) {
                setStatus("Please turn Bluetooth on in Android Settings.");
                return;
            }
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            devices.clear();
            ArrayList<String> labels = new ArrayList<>();
            for (BluetoothDevice device : bonded) {
                devices.add(device);
                labels.add(device.getName() + "  (" + device.getAddress() + ")");
            }
            if (labels.isEmpty()) {
                labels.add("No paired printers found");
            }
            printerPicker.setAdapter(new ArrayAdapter<>(this,
                    android.R.layout.simple_spinner_dropdown_item, labels));
            setStatus("Found " + devices.size() + " paired Bluetooth device(s).");
        } catch (SecurityException e) {
            setStatus("Bluetooth permission error: " + e.getMessage());
        }
    }

    private void connectSelectedPrinter() {
        if (!hasBluetoothPermission()) {
            setStatus("Bluetooth permission has not been granted.");
            return;
        }
        int selected = printerPicker.getSelectedItemPosition();
        if (selected < 0 || selected >= devices.size()) {
            setStatus("Select a paired printer first.");
            return;
        }

        BluetoothDevice device = devices.get(selected);
        connectButton.setEnabled(false);
        printButton.setEnabled(false);
        setStatus("Connecting to " + device.getName() + "…");

        worker.execute(() -> {
            try {
                if (socket != null) {
                    try { socket.close(); } catch (Exception ignored) {}
                }
                BluetoothSocket candidate =
                        device.createRfcommSocketToServiceRecord(SPP_UUID);
                candidate.connect();
                socket = candidate;
                runOnUiThread(() -> {
                    connectButton.setEnabled(true);
                    printButton.setEnabled(true);
                    setStatus("Connected to " + device.getName() + " (" +
                            device.getAddress() + ").");
                });
            } catch (Exception e) {
                socket = null;
                runOnUiThread(() -> {
                    connectButton.setEnabled(true);
                    printButton.setEnabled(false);
                    setStatus("Connection failed: " + e.getClass().getSimpleName() +
                            ": " + e.getMessage());
                });
            }
        });
    }

    private void printTestReceipt() {
        printButton.setEnabled(false);
        setStatus("Sending test receipt…");
        worker.execute(() -> {
            try {
                if (socket == null || !socket.isConnected()) {
                    throw new IllegalStateException("Printer is not connected.");
                }
                OutputStream out = socket.getOutputStream();
                out.write(new byte[]{0x1B, 0x40}); // ESC @ initialize
                out.write(new byte[]{0x1B, 0x61, 0x01}); // center
                out.write("MOMIR PRINTER TEST\n".getBytes(StandardCharsets.US_ASCII));
                out.write("------------------------------\n".getBytes(StandardCharsets.US_ASCII));
                out.write("BIXOLON SRP-350plusIII\n".getBytes(StandardCharsets.US_ASCII));
                out.write("Bluetooth Classic connection OK\n".getBytes(StandardCharsets.US_ASCII));
                out.write("------------------------------\n".getBytes(StandardCharsets.US_ASCII));
                out.write("If you can read this, it printed!\n\n\n".getBytes(StandardCharsets.US_ASCII));
                out.write(new byte[]{0x1B, 0x64, 0x04}); // feed 4 lines
                out.flush();
                runOnUiThread(() -> {
                    printButton.setEnabled(true);
                    setStatus("Test receipt sent. Check the printer.");
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    printButton.setEnabled(socket != null && socket.isConnected());
                    setStatus("Print failed: " + e.getClass().getSimpleName() +
                            ": " + e.getMessage());
                });
            }
        });
    }

    private void setStatus(String message) {
        if (status != null) status.setText(message);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        worker.execute(() -> {
            if (socket != null) {
                try { socket.close(); } catch (Exception ignored) {}
            }
        });
        worker.shutdown();
    }
}
