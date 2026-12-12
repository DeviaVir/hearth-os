package org.hearthos.panel;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Hardened zero-dependency pure-Java MQTT 3.1.1 local LAN client for Home Assistant.
 *
 * Pass-2 hardening:
 *   - Unconditional supervisor startup: startAsync() retries with exponential backoff even if
 *     Wi-Fi / broker is unavailable at boot (never permanently dies after power cut!).
 *   - Passes MQTT retained flag to MessageListener so ThermostatService rejects stale retained
 *     commands and bare retained temperatures on reconnect.
 *   - Publishes MQTT Last Will & Testament (hearthos/<id>/availability = "offline", "online" on connect).
 *   - Mid-packet SocketTimeoutException immediately closes & reconnects (only idle first-byte timeout sends PINGREQ);
 *     tracks pending PINGRESP deadline to detect half-open brokers.
 *   - Non-blocking skip-when-busy publish helper so slow sockets never stall the thermostat or pile up threads.
 *   - Builds Home Assistant discovery payloads via JSONObject (zero JSON injection!) with availability_topic,
 *     valid hvac_action values, read-only relay binary_sensor, and separate protection_state sensor.
 */
public final class MqttLocalClient {
    private static final int MAX_MQTT_PACKET_BYTES = 65536;

    public interface MessageListener {
        void onMessage(String topic, String payload, boolean retained);
    }

    private final String host;
    private final int port;
    private final String clientId;
    private final String username;
    private final String password;
    private final MessageListener listener;
    private final Object writeLock = new Object();
    private final AtomicBoolean publishBusy = new AtomicBoolean(false);

    private volatile boolean running = false;
    private volatile boolean connected = false;
    private volatile Socket socket;
    private volatile OutputStream out;
    private volatile boolean pingOutstanding = false;
    private Thread ioThread;
    private int nextPacketId = 1;
    private volatile String discDeviceId = "";
    private volatile String discRoomName = "";
    private volatile boolean discCoolingInstalled = false;

    public MqttLocalClient(String host, int port, String clientId, String username, String password, MessageListener listener) {
        this.host = host;
        this.port = port;
        this.clientId = clientId;
        this.username = username == null ? "" : username;
        this.password = password == null ? "" : password;
        this.listener = listener;
    }

    public boolean isConnected() {
        return connected;
    }

    /** Configure Home Assistant discovery metadata BEFORE starting supervisor. */
    public void configureDiscovery(String deviceId, String roomName, boolean coolingInstalled) {
        this.discDeviceId = deviceId;
        this.discRoomName = roomName;
        this.discCoolingInstalled = coolingInstalled;
    }

    /** Non-blocking supervised startup: retries indefinitely even if Wi-Fi/broker is down at boot. */
    public synchronized void startSupervised() {
        if (running) return;
        running = true;
        ioThread = new Thread(new Runnable() {
            @Override public void run() { supervisorLoop(); }
        }, "hearth-mqtt");
        ioThread.setDaemon(true);
        ioThread.start();
    }

    /** Synchronous connect (for direct integration tests), then hands off to supervisor loop. */
    public synchronized void connect() throws IOException {
        openAndHandshake();
        if (!running) {
            running = true;
            ioThread = new Thread(new Runnable() {
                @Override public void run() { supervisorLoop(); }
            }, "hearth-mqtt");
            ioThread.setDaemon(true);
            ioThread.start();
        }
    }

    private void openAndHandshake() throws IOException {
        closeSocketOnly();
        Socket s = new Socket();
        socket = s;
        s.connect(new InetSocketAddress(host, port), 4500);
        s.setSoTimeout(25_000);
        synchronized (writeLock) {
            out = s.getOutputStream();
        }

        String willTopic = "hearthos/" + clientId + "/availability";
        ByteArrayOutputStream varHdr = new ByteArrayOutputStream();
        writeUtf8(varHdr, "MQTT");
        varHdr.write(4); // MQTT 3.1.1
        int flags = 0x02 | 0x04 | 0x20; // CleanSession + Will Flag + Will Retain (QoS 0)
        // MQTT 3.1.1 §3.1.2.9: password flag MUST NOT be set unless username flag is also set!
        boolean useUser = !username.isEmpty();
        boolean usePass = useUser && !password.isEmpty();
        if (useUser) flags |= 0x80;
        if (usePass) flags |= 0x40;
        varHdr.write(flags);
        varHdr.write(0);
        varHdr.write(50); // Keepalive 50s

        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        writeUtf8(payload, clientId);
        writeUtf8(payload, willTopic);
        writeUtf8(payload, "offline");
        if (useUser) writeUtf8(payload, username);
        if (usePass) writeUtf8(payload, password);

        sendPacket(0x10, concat(varHdr.toByteArray(), payload.toByteArray()));

        DataInputStream dis = new DataInputStream(s.getInputStream());
        int b0 = dis.readUnsignedByte();
        int remLen = readRemainingLength(dis);
        byte[] connack = new byte[remLen];
        dis.readFully(connack);
        if ((b0 & 0xF0) != 0x20 || remLen < 2 || connack[1] != 0) {
            closeSocketOnly();
            throw new IOException("MQTT CONNACK rejected");
        }
        pingOutstanding = false;
        connected = true;
        publish(willTopic, "online", true);
    }

    private void supervisorLoop() {
        long backoffMs = 2000L;
        while (running) {
            try {
                if (!connected) {
                    openAndHandshake();
                    if (!discDeviceId.isEmpty()) {
                        publishHomeAssistantDiscovery(discDeviceId, discRoomName, discCoolingInstalled);
                    }
                    backoffMs = 2000L;
                }
                Socket s = socket;
                if (s == null) throw new IOException("MQTT socket closed");
                DataInputStream dis = new DataInputStream(s.getInputStream());
                while (running && connected && socket == s) {
                    int hdr;
                    try {
                        // ONLY a timeout BEFORE the first header byte is an idle keepalive trigger!
                        hdr = dis.readUnsignedByte();
                    } catch (SocketTimeoutException ste) {
                        if (pingOutstanding) {
                            throw new IOException("MQTT PINGRESP timeout (half-open broker)");
                        }
                        pingOutstanding = true;
                        sendPacket(0xC0, new byte[0]); // PINGREQ
                        continue;
                    }
                    // Any SocketTimeoutException inside the packet body propagates out and reconnects cleanly
                    int remLen = readRemainingLength(dis);
                    byte[] body = new byte[remLen];
                    if (remLen > 0) dis.readFully(body);

                    int ptype = hdr & 0xF0;
                    if (ptype == 0xD0) { // PINGRESP
                        pingOutstanding = false;
                    } else if (ptype == 0x30 && remLen >= 2) { // PUBLISH
                        boolean retained = (hdr & 0x01) != 0;
                        int tlen = ((body[0] & 0xFF) << 8) | (body[1] & 0xFF);
                        if (2 + tlen <= remLen) {
                            int pos = 2;
                            String topic = new String(body, pos, tlen, StandardCharsets.UTF_8);
                            pos += tlen;
                            int qos = (hdr >> 1) & 0x03;
                            if (qos > 0) pos += 2;
                            if (pos <= remLen) {
                                String msg = new String(body, pos, remLen - pos, StandardCharsets.UTF_8);
                                if (listener != null) listener.onMessage(topic, msg, retained);
                            }
                        }
                    }
                }
            } catch (Exception e) {
                connected = false;
                closeSocketOnly();
                if (!running) break;
                try { Thread.sleep(backoffMs); } catch (InterruptedException ie) { break; }
                backoffMs = Math.min(30_000L, backoffMs * 2L);
            }
        }
    }

    /** Non-blocking guard for periodic telemetry pushes: skips tick if previous write is still in flight. */
    public boolean tryBeginPublishBatch() {
        return connected && publishBusy.compareAndSet(false, true);
    }

    public void endPublishBatch() {
        publishBusy.set(false);
    }

    public void publish(String topic, String payload, boolean retain) throws IOException {
        if (!connected) return;
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeUtf8(body, topic);
        body.write((payload == null ? "" : payload).getBytes(StandardCharsets.UTF_8));
        sendPacket(0x30 | (retain ? 0x01 : 0x00), body.toByteArray());
    }

    public void subscribe(String topic) throws IOException {
        if (!connected) return;
        int pid;
        synchronized (writeLock) {
            pid = nextPacketId;
            nextPacketId = (nextPacketId >= 65535) ? 1 : (nextPacketId + 1);
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write((pid >> 8) & 0xFF);
        body.write(pid & 0xFF);
        writeUtf8(body, topic);
        body.write(0);
        sendPacket(0x82, body.toByteArray());
    }

    public void publishHomeAssistantDiscovery(String deviceId, String roomName) throws IOException {
        publishHomeAssistantDiscovery(deviceId, roomName, false);
    }

    public void publishHomeAssistantDiscovery(String deviceId, String roomName, boolean coolingInstalled) throws IOException {
        this.discDeviceId = deviceId;
        this.discRoomName = roomName;
        this.discCoolingInstalled = coolingInstalled;

        String prefix = "hearthos/" + deviceId;
        String availTopic = prefix + "/availability";
        try {
            JSONObject dev = new JSONObject();
            dev.put("identifiers", new JSONArray().put(deviceId));
            dev.put("name", "HearthOS " + roomName);
            dev.put("manufacturer", "HearthOS");
            dev.put("model", "Shelly Wall Display Gen 1 (X1)");
            dev.put("sw_version", OtaManager.CURRENT_VERSION);

            JSONArray modes = new JSONArray().put("off").put("heat");
            if (coolingInstalled) modes.put("cool");
            JSONArray presets = new JSONArray().put("schedule").put("manual").put("eco").put("away").put("boost");

            JSONObject climate = new JSONObject();
            climate.put("name", "Thermostat");
            climate.put("unique_id", deviceId + "_climate");
            climate.put("device", dev);
            climate.put("availability_topic", availTopic);
            climate.put("modes", modes);
            climate.put("preset_modes", presets);
            climate.put("current_temperature_topic", prefix + "/thermostat/current_temp");
            climate.put("temperature_state_topic", prefix + "/thermostat/target_temp");
            climate.put("temperature_command_topic", prefix + "/thermostat/set_target");
            climate.put("mode_state_topic", prefix + "/thermostat/mode");
            climate.put("mode_command_topic", prefix + "/thermostat/set_mode");
            climate.put("action_topic", prefix + "/thermostat/action");
            climate.put("preset_mode_state_topic", prefix + "/thermostat/preset");
            climate.put("preset_mode_command_topic", prefix + "/thermostat/set_preset");
            climate.put("min_temp", 10);
            climate.put("max_temp", 30);
            climate.put("temp_step", 0.5);
            publish("homeassistant/climate/" + deviceId + "/config", climate.toString(), true);

            JSONObject relay = new JSONObject();
            relay.put("name", "Heating Relay");
            relay.put("unique_id", deviceId + "_relay0");
            relay.put("device", dev);
            relay.put("availability_topic", availTopic);
            relay.put("device_class", "heat");
            relay.put("state_topic", prefix + "/relay0/state");
            relay.put("payload_on", "ON");
            relay.put("payload_off", "OFF");
            publish("homeassistant/binary_sensor/" + deviceId + "_relay0/config", relay.toString(), true);

            JSONObject prot = new JSONObject();
            prot.put("name", "Protection State");
            prot.put("unique_id", deviceId + "_protection");
            prot.put("device", dev);
            prot.put("availability_topic", availTopic);
            prot.put("state_topic", prefix + "/thermostat/protection_state");
            publish("homeassistant/sensor/" + deviceId + "_protection/config", prot.toString(), true);
        } catch (Exception e) {
            throw new IOException("Failed to serialize HA discovery JSON", e);
        }

        subscribe(prefix + "/thermostat/set_target");
        subscribe(prefix + "/thermostat/set_preset");
        subscribe(prefix + "/thermostat/set_mode");
        subscribe(prefix + "/external/temperature");
    }

    /** Non-blocking close: never blocks caller on half-open TCP writes! */
    public void close() {
        running = false;
        connected = false;
        closeSocketOnly();
        if (ioThread != null) ioThread.interrupt();
    }

    /** H20: Close socket FIRST to unblock any stalled writer immediately without waiting on writeLock! */
    private void closeSocketOnly() {
        Socket s = socket;
        socket = null;
        out = null;
        if (s != null) {
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    private void sendPacket(int fixedHeader, byte[] body) throws IOException {
        ByteArrayOutputStream pkt = new ByteArrayOutputStream();
        pkt.write(fixedHeader);
        int x = body.length;
        do {
            int digit = x % 128;
            x /= 128;
            if (x > 0) digit |= 0x80;
            pkt.write(digit);
        } while (x > 0);
        pkt.write(body);
        byte[] wire = pkt.toByteArray();
        synchronized (writeLock) {
            OutputStream os = out;
            if (os == null) throw new IOException("MQTT not connected");
            os.write(wire);
            os.flush();
        }
    }

    private static int readRemainingLength(DataInputStream dis) throws IOException {
        int mult = 1, val = 0, digit, count = 0;
        do {
            if (++count > 4) throw new IOException("Malformed MQTT remaining length (>4 bytes)");
            digit = dis.readUnsignedByte();
            val += (digit & 127) * mult;
            if (val > MAX_MQTT_PACKET_BYTES) throw new IOException("MQTT packet exceeds 64 KB cap");
            mult *= 128;
        } while ((digit & 128) != 0);
        return val;
    }

    private static void writeUtf8(ByteArrayOutputStream bos, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        bos.write((b.length >> 8) & 0xFF);
        bos.write(b.length & 0xFF);
        bos.write(b);
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
