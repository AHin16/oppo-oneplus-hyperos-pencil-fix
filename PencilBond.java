import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.widget.Toast;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class PencilBond {
    private static final String OPPO_NAME = "OPPO Pencil 2";
    private static final String ONEPLUS_NAME = "OnePlus Pencil Pro";
    private static final String OPPO_FIRMWARE = "4d4504";
    private static final String ONEPLUS_FIRMWARE = "4d4503";
    private static final UUID DEVICE_INFO = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb");
    private static final UUID FIRMWARE_REVISION = UUID.fromString("00002a26-0000-1000-8000-00805f9b34fb");
    private static final UUID SOFTWARE_REVISION = UUID.fromString("00002a28-0000-1000-8000-00805f9b34fb");
    private static final UUID PENCIL_CONTROL = UUID.fromString("18092dbc-2a69-11ec-8d3d-0242ac130003");
    private static final UUID PENCIL_COMMAND = UUID.fromString("18093046-2a69-11ec-8d3d-0242ac130003");
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final UUID BATTERY_SERVICE = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb");
    private static final UUID BATTERY_LEVEL = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb");
    private static final byte[] QUERY_VERSION = {44, 6, 1, 5};
    private static final byte[] ENABLE_PENCIL = {44, (byte) 0x90, 1, 1, 1};
    private static final byte[] HALL_DOCKED = {44, 56, 1, 1};
    private static final byte[] HALL_UNDOCKED = {44, 57, 1, 1};
    private static final Path PRESENT = Path.of("/sys/class/oplus_wireless/pencil/present");
    private static final Path BLE_MAC = Path.of("/sys/class/oplus_wireless/pencil/ble_mac_addr");
    /** OnePlus Pencil / OPPO Pencil 2 共用 4d45 前缀固件族，按实际读到的版本号决定协议分支。 */
    private static final String PENCIL_FIRMWARE = "4d45";

    static boolean isPencilName(String name) {
        return name != null && name.toLowerCase(Locale.ROOT).contains("pencil");
    }

    public static void main(String[] args) {
        try {
            System.exit(run(args));
        } catch (Exception error) {
            error.printStackTrace();
            System.exit(1);
        }
    }

    private static int run(String[] args) throws Exception {
        String action = args.length == 0 ? "bond" : args[0];
        Context context = shellContext();
        BluetoothAdapter adapter = context.getSystemService(BluetoothManager.class).getAdapter();
        if ("battery-toast".equals(action)) {
            return showBattery(context, adapter, Path.of(args[1]), args[2]);
        }
        if ("serve-oneplus".equals(action)) {
            return serveOnePlus(context, adapter, Path.of(args[1]), Path.of(args[2]), args[3]);
        }
        if ("bond".equals(action)) {
            if (!adapter.isEnabled()) {
                System.out.println("Bluetooth is off. Turn it on before pairing.");
                return 2;
            }
            String hexAddress = args.length > 1 ? args[1] : null;
            if (hexAddress == null) {
                Matcher address = Pattern.compile("^0x([a-fA-F0-9]{1,12})_")
                        .matcher(Files.readString(BLE_MAC));
                if (address.find()) {
                    hexAddress = address.group(1);
                }
            }
            if (hexAddress == null || hexAddress.isEmpty()) {
                System.out.println("No pencil BLE address. Dock the pencil first.");
                return 2;
            }
            return bond(addressedDevice(adapter, hexAddress), null);
        }

        BluetoothDevice selected = findBondedPencilAny(adapter);
        if (selected == null) {
            System.out.println("No bonded OPPO Pencil 2.");
            return 6;
        }
        attributeToShell(selected);
        if (selected.getBondState() != BluetoothDevice.BOND_BONDED || !isPencilName(selected.getName())) {
            System.out.println("Expected a bonded OPPO Pencil 2.");
            return 6;
        }
        Path marker = "serve".equals(action) ? Path.of(args[1]) : null;
        return probe(context, selected, "enable".equals(action) || marker != null, marker, null);
    }

    private static Context shellContext() throws Exception {
        Looper.prepareMainLooper();
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Object thread = activityThread.getMethod("systemMain").invoke(null);
        Context context = (Context) activityThread.getMethod("getSystemContext").invoke(thread);
        Class<?> initializer = Class.forName("android.bluetooth.BluetoothFrameworkInitializer");
        Class<?> serviceManager = Class.forName("android.os.BluetoothServiceManager");
        if (initializer.getMethod("getBluetoothServiceManager").invoke(null) == null) {
            initializer.getMethod("setBluetoothServiceManager", serviceManager)
                    .invoke(null, serviceManager.getConstructor().newInstance());
        }
        return context.createPackageContext("com.android.shell", 0);
    }

    private static BluetoothDevice addressedDevice(BluetoothAdapter adapter, String hexAddress) throws Exception {
        String digits = hexAddress.replace(":", "").replace("0x", "").replace("0X", "").trim();
        long address = Long.parseUnsignedLong(digits, 16);
        if (address == 0 || address > 0xffffffffffffL) {
            throw new IllegalArgumentException("Invalid docked pencil address");
        }
        String mac = String.format(Locale.ROOT, "%012X", address).replaceAll("(.{2})(?!$)", "$1:");
        BluetoothDevice device = adapter.getRemoteDevice(mac);
        attributeToShell(device);
        return device;
    }

    private static void attributeToShell(BluetoothDevice device) throws Exception {
        AttributionSource source = new AttributionSource.Builder(Process.myUid())
                .setPackageName("com.android.shell").build();
        BluetoothDevice.class.getMethod("setAttributionSource", AttributionSource.class).invoke(device, source);
    }

    private static BluetoothDevice findBondedPencil(BluetoothAdapter adapter, String name) {
        BluetoothDevice selected = null;
        for (BluetoothDevice device : adapter.getBondedDevices()) {
            if (name.equals(device.getName())) {
                if (selected != null) {
                    System.out.println("Multiple bonded devices named " + name);
                    return null;
                }
                selected = device;
            }
        }
        return selected;
    }

    /** 名称里带 Pencil 即认为是笔（OnePlus Pencil / OnePlus Pencil Pro / OPPO Pencil 2 …）。 */
    private static BluetoothDevice findBondedPencilAny(BluetoothAdapter adapter) {
        for (BluetoothDevice device : adapter.getBondedDevices()) {
            if (isPencilName(device.getName())) {
                return device;
            }
        }
        return null;
    }

    private static int showBattery(Context context, BluetoothAdapter adapter, Path docked, String address)
            throws Exception {
        PowerManager power = context.getSystemService(PowerManager.class);
        if (!adapter.isEnabled() || !power.isInteractive()) {
            return 0;
        }
        BluetoothDevice device = addressedDevice(adapter, address);
        for (int attempt = 0; attempt < 16 && Files.exists(docked); attempt++) {
            String name = device.getName();
            if (!isPencilName(name)) {
                return 6;
            }
            if (name != null && device.getBondState() == BluetoothDevice.BOND_BONDED) {
                int level = readBattery(context, device);
                if (level < 0) {
                    System.out.println("Pencil battery level unavailable");
                    return 8;
                }
                if (Files.exists(docked) && power.isInteractive()) {
                    return showBatteryToast(context, name + " · " + level + "%");
                }
                return 0;
            }
            Thread.sleep(500);
        }
        return 0;
    }

    private static int readBattery(Context context, BluetoothDevice device) throws InterruptedException {
        BatteryProbe probe = new BatteryProbe();
        BluetoothGatt gatt = device.connectGatt(context, false, probe, BluetoothDevice.TRANSPORT_LE);
        if (gatt == null) {
            return -1;
        }
        try {
            return probe.done.await(6, TimeUnit.SECONDS) ? probe.level : -1;
        } finally {
            gatt.close();
        }
    }

    private static int showBatteryToast(Context context, String message) {
        Looper looper = Looper.myLooper();
        Context shell = new ContextWrapper(context) {
            public String getOpPackageName() {
                return getPackageName();
            }
        };
        Toast toast = Toast.makeText(shell, message, Toast.LENGTH_LONG);
        boolean[] shown = {false};
        toast.addCallback(new Toast.Callback() {
            @Override
            public void onToastShown() {
                shown[0] = true;
                System.out.println("Battery popup shown: " + message);
            }

            @Override
            public void onToastHidden() {
                System.exit(shown[0] ? 0 : 9);
            }
        });
        new Handler(looper).postDelayed(() -> {
            toast.cancel();
            System.exit(shown[0] ? 0 : 9);
        }, 7000);
        toast.show();
        Looper.loop();
        return 9;
    }

    private static final class BatteryProbe extends BluetoothGattCallback {
        private final CountDownLatch done = new CountDownLatch(1);
        private int level = -1;

        @Override
        public void onConnectionStateChange(BluetoothGatt gatt, int status, int state) {
            if (status != BluetoothGatt.GATT_SUCCESS || state != BluetoothGatt.STATE_CONNECTED
                    || !gatt.discoverServices()) {
                done.countDown();
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            BluetoothGattService service = status == BluetoothGatt.GATT_SUCCESS
                    ? gatt.getService(BATTERY_SERVICE) : null;
            BluetoothGattCharacteristic characteristic = service == null ? null : service.getCharacteristic(BATTERY_LEVEL);
            if (characteristic == null || !gatt.readCharacteristic(characteristic)) {
                done.countDown();
            }
        }

        @Override
        public void onCharacteristicRead(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic,
                                         byte[] value, int status) {
            if (status == BluetoothGatt.GATT_SUCCESS && BATTERY_LEVEL.equals(characteristic.getUuid())
                    && value.length == 1 && Byte.toUnsignedInt(value[0]) <= 100) {
                level = Byte.toUnsignedInt(value[0]);
            }
            done.countDown();
        }
    }

    private static int serveOnePlus(Context context, BluetoothAdapter adapter, Path marker, Path ready,
                                    String address) throws Exception {
        if (!adapter.isEnabled() || !Files.exists(marker)) {
            return 2;
        }
        BluetoothDevice device;
        if ("-".equals(address)) {
            device = findBondedPencilAny(adapter);
            if (device == null) {
                return 6;
            }
            attributeToShell(device);
        } else {
            device = addressedDevice(adapter, address);
            String name = device.getName();
            if (!isPencilName(name)) {
                System.out.println("Dock address belongs to a different Bluetooth device: " + name);
                return 6;
            }
            int result = bond(device, marker);
            if (result != 0 || !Files.exists(marker)) {
                return result;
            }
        }
        if (device.getBondState() != BluetoothDevice.BOND_BONDED || !isPencilName(device.getName())) {
            System.out.println("Expected a bonded pencil, got " + device.getName());
            return 6;
        }
        System.out.println("Pencil ready for GATT. Device name=" + device.getName());
        return probe(context, device, true, marker, ready);
    }

    private static int bond(BluetoothDevice device, Path marker) throws Exception {
        int state = device.getBondState();
        System.out.println("Initial bond state=" + state);
        if (state == BluetoothDevice.BOND_BONDED) {
            return 0;
        }
        if (state != BluetoothDevice.BOND_BONDING) {
            boolean accepted = (Boolean) BluetoothDevice.class.getMethod("createBond", int.class)
                    .invoke(device, BluetoothDevice.TRANSPORT_LE);
            System.out.println("BLE bond request accepted=" + accepted);
            if (!accepted) {
                return 3;
            }
        }
        for (int attempt = 0; attempt < 32; attempt++) {
            if (marker != null && !Files.exists(marker)) {
                return 0;
            }
            Thread.sleep(1000);
            int current = device.getBondState();
            if (current != state) {
                state = current;
                System.out.println("Bond state=" + state);
            }
            if (state == BluetoothDevice.BOND_BONDED) {
                System.out.println("Pencil bonded. Device name=" + device.getName());
                return 0;
            }
            if (state == BluetoothDevice.BOND_NONE && attempt >= 3) {
                return 4;
            }
        }
        return 5;
    }

    private static int probe(Context context, BluetoothDevice device, boolean enable, Path marker,
                             Path ready) throws Exception {
        VersionProbe probe = new VersionProbe(enable, ready == null ? OPPO_FIRMWARE : PENCIL_FIRMWARE);
        BluetoothGatt gatt = device.connectGatt(context, false, probe, BluetoothDevice.TRANSPORT_LE);
        if (gatt == null) {
            return 7;
        }
        try {
            if (!probe.done.await(25, TimeUnit.SECONDS) || !probe.readVersion || (enable && !probe.enabled)) {
                return 8;
            }
            if (!enable) {
                return 0;
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(75);
            int previous = -1;
            boolean resume = false;
            while (!probe.disconnected && (marker != null ? Files.exists(marker) : System.nanoTime() < deadline)) {
                String state = Files.readString(marker != null ? marker : PRESENT).trim();
                int docked = "0".equals(state) ? 0 : "1".equals(state) ? 1 : -1;
                if (docked != -1 && docked != previous) {
                    if (ready == null) {
                        if (probe.sendHall(gatt, docked == 1)) {
                            resume = previous == 1 && docked == 0;
                            previous = docked;
                        }
                    } else {
                        Files.writeString(ready, "0\n");
                        if (!probe.writeAndWait(gatt, docked == 1 ? HALL_DOCKED : HALL_UNDOCKED)) {
                            return 8;
                        }
                        if (docked == 0) {
                            if (previous != 0 && !probe.writeAndWait(gatt, ENABLE_PENCIL)) {
                                return 8;
                            }
                            if (probe.disconnected || !Files.exists(marker)) {
                                return 8;
                            }
                            Files.writeString(ready, "1 " + probe.firmware() + "\n");
                            System.out.println("Pencil GATT ready, firmware=" + probe.firmware());
                        }
                        previous = docked;
                    }
                } else if (ready == null && docked == 0 && resume && probe.resume(gatt)) {
                    resume = false;
                }
                Thread.sleep(150);
            }
            return 0;
        } catch (NoSuchFileException error) {
            if (marker != null && !Files.exists(marker)) {
                return 0;
            }
            throw error;
        } finally {
            try {
                if (ready != null) {
                    Files.writeString(ready, "0\n");
                }
            } finally {
                gatt.close();
            }
        }
    }

    private static final class VersionProbe extends BluetoothGattCallback {
        private final CountDownLatch done = new CountDownLatch(1);
        private final boolean enable;
        private final String firmwarePrefix;
        private BluetoothGattCharacteristic command;
        private String firmware;

        String firmware() {
            return firmware == null ? "" : firmware;
        }
        private String lastReply;
        private byte[] pending;
        private CountDownLatch writeComplete;
        private boolean writeSucceeded;
        private boolean queryWritten;
        private volatile boolean disconnected;
        private volatile boolean enabled;
        private volatile boolean readVersion;

        VersionProbe(boolean enable, String firmwarePrefix) {
            this.enable = enable;
            this.firmwarePrefix = firmwarePrefix;
        }

        @Override
        public void onConnectionStateChange(BluetoothGatt gatt, int status, int state) {
            System.out.printf("GATT connection status=%d state=%d%n", status, state);
            if (status == BluetoothGatt.GATT_SUCCESS && state == BluetoothGatt.STATE_CONNECTED
                    && gatt.discoverServices()) {
                return;
            }
            disconnected = true;
            done.countDown();
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            System.out.println("GATT discovery status=" + status);
            if (status != BluetoothGatt.GATT_SUCCESS) {
                done.countDown();
                return;
            }
            for (BluetoothGattService service : gatt.getServices()) {
                System.out.println("Service " + service.getUuid());
            }
            BluetoothGattService service = gatt.getService(PENCIL_CONTROL);
            command = service == null ? null : service.getCharacteristic(PENCIL_COMMAND);
            if (command != null) {
                BluetoothGattDescriptor descriptor = command.getDescriptor(CCCD);
                byte[] value = (command.getProperties() & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
                        ? BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                        : BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
                if (descriptor != null && gatt.setCharacteristicNotification(command, true)
                        && gatt.writeDescriptor(descriptor, value) == BluetoothGatt.GATT_SUCCESS) {
                    return;
                }
            }
            BluetoothGattService info = gatt.getService(DEVICE_INFO);
            BluetoothGattCharacteristic version = info == null ? null : info.getCharacteristic(FIRMWARE_REVISION);
            if (version == null && info != null) {
                version = info.getCharacteristic(SOFTWARE_REVISION);
            }
            if (version == null || !gatt.readCharacteristic(version)) {
                done.countDown();
            }
        }

        @Override
        public synchronized void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
            System.out.println("CCCD write status=" + status);
            if (status != BluetoothGatt.GATT_SUCCESS || !writeCommand(gatt, QUERY_VERSION)) {
                done.countDown();
            }
        }

        private boolean writeCommand(BluetoothGatt gatt, byte[] payload) {
            int type = (command.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
                    ? BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    : BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
            int status = gatt.writeCharacteristic(command, payload, type);
            System.out.printf("GATT queued %s status=%d writeType=%d%n", HexFormat.of().formatHex(payload), status, type);
            if (status != BluetoothGatt.GATT_SUCCESS) {
                return false;
            }
            pending = payload;
            return true;
        }

        @Override
        public synchronized void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic,
                                                          byte[] value) {
            if (!PENCIL_COMMAND.equals(characteristic.getUuid())) {
                return;
            }
            String hex = HexFormat.of().formatHex(value);
            if (!hex.equals(lastReply)) {
                System.out.println("Pencil reply=" + hex);
                lastReply = hex;
            }
            if (!readVersion && value.length > 4 && value[0] == 44 && value[1] == 6) {
                int length = Byte.toUnsignedInt(value[3]);
                if (length > 0 && length <= value.length - 4) {
                    reportVersion(value, 4, length);
                    afterQuery(gatt);
                }
            }
        }

        @Override
        public synchronized void onCharacteristicWrite(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic,
                                                        int status) {
            if (!PENCIL_COMMAND.equals(characteristic.getUuid()) || pending == null) {
                return;
            }
            byte[] payload = pending;
            pending = null;
            System.out.printf("GATT completed %s status=%d%n", HexFormat.of().formatHex(payload), status);
            boolean success = status == BluetoothGatt.GATT_SUCCESS;
            if (writeComplete != null) {
                writeSucceeded = success;
                writeComplete.countDown();
                writeComplete = null;
            } else if (payload == QUERY_VERSION) {
                queryWritten = success;
                if (success) {
                    afterQuery(gatt);
                } else {
                    done.countDown();
                }
            } else if (payload == ENABLE_PENCIL) {
                enabled = success;
                done.countDown();
            }
        }

        private void afterQuery(BluetoothGatt gatt) {
            if (!readVersion || !queryWritten) {
                return;
            }
            if (!enable || !firmware.startsWith(firmwarePrefix) || !writeCommand(gatt, ENABLE_PENCIL)) {
                done.countDown();
            }
        }

        synchronized boolean sendHall(BluetoothGatt gatt, boolean docked) {
            return pending == null && writeCommand(gatt, docked ? HALL_DOCKED : HALL_UNDOCKED);
        }

        synchronized boolean resume(BluetoothGatt gatt) {
            return pending == null && writeCommand(gatt, ENABLE_PENCIL);
        }

        boolean writeAndWait(BluetoothGatt gatt, byte[] payload) throws InterruptedException {
            CountDownLatch completed = new CountDownLatch(1);
            synchronized (this) {
                if (disconnected || pending != null || !writeCommand(gatt, payload)) {
                    return false;
                }
                writeComplete = completed;
            }
            return completed.await(5, TimeUnit.SECONDS) && writeSucceeded;
        }

        @Override
        public void onCharacteristicRead(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic,
                                         byte[] value, int status) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                reportVersion(value, 0, value.length);
            } else {
                System.out.println("GATT version read status=" + status);
            }
            done.countDown();
        }

        private void reportVersion(byte[] value, int offset, int length) {
            String text = new String(value, offset, length, StandardCharsets.US_ASCII).trim();
            System.out.println("Pen firmware version=" + text.replaceAll("[^ -~]", "?"));
            firmware = HexFormat.of().formatHex(value, offset, offset + length);
            // 有的笔返回原始字节 4d 45 04，有的返回可打印字符串 "4D45.04.00.0B"，统一归一成小写十六进制串
            if (text.matches("[0-9A-Fa-f]{2,4}(\\.[0-9A-Fa-f]{2,4})+")) {
                firmware = text.replace(".", "").toLowerCase(Locale.ROOT);
            }
            System.out.println("Firmware version bytes=" + firmware);
            readVersion = true;
        }
    }
}
