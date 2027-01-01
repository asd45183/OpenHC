package io.github.gcbond.openhc.wifi;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * 底层直连组的命令行入口。由 OpenHC 经车机本机的网络 ADB、以 root 身份运行：
 * {@code su 0 sh -c 'CLASSPATH=<OpenHC 安装包> app_process /system/bin
 * io.github.gcbond.openhc.wifi.SupplicantP2pMain start:<频率>:<结果文件>' }。
 *
 * <p>为什么要有它：这台车机的安卓框架里没有 WifiP2pService / WiFi Direct feature，普通应用拿不到 WifiP2pManager；
 * 但 wpa_supplicant 的 P2P 实例是活的。这里用系统自带的 wpa_cli（不是 Android 的 LocalSocket：车机的 wpa_supplicant
 * 控制口是 SOCK_DGRAM，LocalSocket 默认是 SOCK_STREAM）建 autonomous GO，用 wpa_cli 的动作文件抓
 * P2P-GROUP-STARTED，再给组接口配 192.168.49.1。组和地址都只在运行时，不写系统分区、不保存持久组。
 *
 * <p>wpa_cli -B 动作守护进程会以 wifi 用户运行，动作脚本和日志放在 /data/vendor/wifi/wpa（wifi 可写），
 * 不用 /data/local/tmp（wifi 写不了）。动作日志里有组名和口令，读完、拆完就删，不打印到标准输出，也不写应用日志。
 *
 * <p>输出一行：{@code OPENHC_P2P_GROUP|结果|说明}。结果：DONE、UNSUPPORTED（没有 wpa_cli/P2P 控制口）、
 * DENIED（不是 root）、FAILED（建组、配网卡或写结果文件失败）。组信息（含组名和口令）只写进参数给的、应用私有目录里的文件。
 */
public final class SupplicantP2pMain {
    public static final String HEADER = "OPENHC_P2P_GROUP";
    private static final String SOCKET_DIR = "/data/vendor/wifi/wpa/sockets";
    private static final String P2P_IFACE = "p2p0";
    private static final String WPA_CLI = "/vendor/bin/wpa_cli";
    private static final String ACTION_DIR = "/data/vendor/wifi/wpa";
    private static final String ACTION_SCRIPT = ACTION_DIR + "/openhc-p2p-action.sh";
    private static final String ACTION_LOG = ACTION_DIR + "/openhc-p2p-action.log";
    private static final String ACTION_PID = ACTION_DIR + "/openhc-p2p-action.pid";
    private static final String LOCAL_IP = "192.168.49.1";
    private static final String LOCAL_IP_PREFIX = "192.168.49.1/24";
    private static final String IP_BIN = "/system/bin/ip";
    private static final long GROUP_WAIT_MS = 4_000L;
    private static final long ACTION_WAIT_MS = 2_000L;
    private static final String ACTION_CONTENT =
        "#!/system/bin/sh\n"
            + "case \"$2\" in\n"
            + "  P2P-GROUP-STARTED|P2P-GROUP-REMOVED|P2P-GO-NEG-FAILURE)\n"
            + "    printf '%s\\n' \"$*\" >> " + ACTION_LOG + "\n"
            + "    ;;\n"
            + "esac\n";

    private SupplicantP2pMain() {
    }

    public static void main(String[] args) {
        String status = "FAILED";
        String detail = "";
        File jsonFile = null;
        try {
            if (android.os.Process.myUid() != 0) {
                status = "DENIED";
                detail = "not root";
            } else if (args.length != 1) {
                status = "FAILED";
                detail = "bad arguments";
            } else {
                String[] parts = args[0].split(":", 3);
                if ("start".equals(parts[0])) {
                    if (parts.length != 3) throw new Failure("FAILED", "bad start arguments");
                    int frequency = parseInt(parts[1], 0);
                    jsonFile = new File(parts[2]);
                    start(frequency, jsonFile);
                    status = "DONE";
                    detail = "";
                } else if ("stop".equals(parts[0])) {
                    if (parts.length != 2) throw new Failure("FAILED", "bad stop arguments");
                    stop(parts[1]);
                    status = "DONE";
                    detail = "";
                } else {
                    throw new Failure("FAILED", "unknown command");
                }
            }
        } catch (Failure f) {
            status = f.status;
            detail = f.getMessage();
        } catch (Throwable t) {
            status = "FAILED";
            detail = t.getClass().getSimpleName() + (t.getMessage() == null ? "" : ": " + t.getMessage());
        }
        if (!"DONE".equals(status) && jsonFile != null) {
            writeError(jsonFile, detail);
        }
        System.out.println(HEADER + "|" + status + "|" + sanitize(detail));
        System.exit(0);
    }

    /** 建组、配好组接口地址、把结果写成应用私有目录里的 JSON。失败时抛 [Failure]，组会尽力拆掉。 */
    private static void start(int requestedFrequency, File jsonFile) throws Exception {
        killActionDaemon();
        deleteActionFiles();
        removeStaleGroups();
        try {
            writeActionScript();
            startActionDaemon();
            String event = addGroup(requestedFrequency);
            SupplicantP2pEvent.Group group = SupplicantP2pEvent.parseGroupStarted(event);
            if (group == null) {
                removeStaleGroups();
                throw new Failure("FAILED", "读不到 P2P-GROUP-STARTED 的组名、频率或网卡");
            }
            if (!"GO".equals(group.role)) {
                removeGroup(group.ifname);
                throw new Failure("FAILED", "直连组不是组主（role=" + group.role + "）");
            }
            if (isBlank(group.passphrase) && isBlank(group.psk)) {
                removeGroup(group.ifname);
                throw new Failure("FAILED", "直连组没有口令");
            }
            try {
                waitForInterface(group.ifname, 2_000L);
                runStrict(IP_BIN, "link", "set", "dev", group.ifname, "up");
                // 组网卡可能沿用 p2p0，上一次留下的 IPv4 要先清掉，应用才会拿到唯一的 192.168.49.1。
                try {
                    run(IP_BIN, "-4", "addr", "flush", "dev", group.ifname);
                } catch (Exception ignored) {
                }
                ensureAddress(group.ifname);
                String mac = readTrim("/sys/class/net/" + group.ifname + "/address");
                JSONObject out = new JSONObject();
                out.put("ok", true);
                out.put("iface", group.ifname);
                out.put("ssid", group.ssid);
                out.put("passphrase", group.passphrase == null ? "" : group.passphrase);
                out.put("psk", group.psk == null ? "" : group.psk);
                out.put("goDevAddr", group.goDeviceAddress == null ? "" : group.goDeviceAddress);
                out.put("bssid", mac);
                out.put("freq", group.frequencyMhz);
                out.put("requestedFreq", requestedFrequency);
                out.put("localIp", LOCAL_IP);
                out.put("error", "");
                writeJson(jsonFile, out);
            } catch (Exception e) {
                removeGroup(group.ifname);
                if (e instanceof Failure) throw e;
                throw new Failure("FAILED", "配置直连组网卡失败：" + describe(e));
            }
        } catch (Failure f) {
            throw f;
        } catch (Exception e) {
            removeStaleGroups();
            throw new Failure("FAILED", describe(e));
        } finally {
            killActionDaemon();
            deleteActionFiles();
        }
    }

    /** 拆掉组接口。已经不存在时也按拆掉处理；P2P 控制口连不上才报错。 */
    private static void stop(String iface) throws Exception {
        try {
            wpaCli("p2p_group_remove", iface);
        } catch (Exception ignored) {
            // 组可能已经没了；继续清地址。
        }
        try {
            run(IP_BIN, "-4", "addr", "flush", "dev", iface);
        } catch (Exception ignored) {
            // 组网卡已经随组消失时这里会失败，正常。
        }
        killActionDaemon();
        deleteActionFiles();
    }

    private static void writeActionScript() throws IOException {
        File script = new File(ACTION_SCRIPT);
        byte[] data = ACTION_CONTENT.getBytes(StandardCharsets.UTF_8);
        try (FileOutputStream out = new FileOutputStream(script, false)) {
            out.write(data);
        }
        setMode(script, 0755);
    }

    private static void startActionDaemon() throws IOException {
        ProcessBuilder builder = new ProcessBuilder(
            WPA_CLI, "-p", SOCKET_DIR, "-i", P2P_IFACE,
            "-a", ACTION_SCRIPT, "-B", "-P", ACTION_PID
        );
        builder.redirectErrorStream(true);
        Process process = builder.start();
        try {
            process.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("启动 wpa_cli 动作守护进程被中断");
        }
        long deadline = System.currentTimeMillis() + ACTION_WAIT_MS;
        File pid = new File(ACTION_PID);
        while (!pid.isFile()) {
            if (System.currentTimeMillis() >= deadline) throw new IOException("wpa_cli 动作守护进程没起来");
            try {
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("等待 wpa_cli 动作守护进程被中断");
            }
        }
        try {
            Thread.sleep(150L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void killActionDaemon() {
        File pidFile = new File(ACTION_PID);
        if (!pidFile.isFile()) return;
        String pid = readTrim(ACTION_PID);
        if (!pid.isEmpty() && isActionDaemon(pid)) {
            try {
                run("kill", pid);
            } catch (IOException ignored) {
            }
        }
        pidFile.delete();
    }

    private static boolean isActionDaemon(String pid) {
        if (pid.isEmpty()) return false;
        try {
            String cmd = readAll("/proc/" + pid + "/cmdline", 4096).replace('\0', ' ');
            return cmd.contains("wpa_cli") && cmd.contains(ACTION_SCRIPT);
        } catch (Exception e) {
            return false;
        }
    }

    private static void deleteActionFiles() {
        new File(ACTION_LOG).delete();
        new File(ACTION_PID).delete();
        new File(ACTION_SCRIPT).delete();
    }

    /**
     * 进程被杀后可能留下上一次的直连组：建组前先拆掉 p2p-* 网卡，以及直接建在 p2p0 上的组（这台车机的配置没设
     * use_p2p_group_interface，组网卡可能就是 p2p0）。失败不拦后面的建组。
     */
    private static void removeStaleGroups() {
        try {
            wpaCli("p2p_group_remove", P2P_IFACE);
        } catch (Exception ignored) {
            // 没有组时这里会失败，正常。
        }
        File dir = new File("/sys/class/net");
        String[] names = dir.list();
        boolean removed = false;
        if (names != null) {
            for (String name : names) {
                if (!name.startsWith("p2p-")) continue;
                try {
                    wpaCli("p2p_group_remove", name);
                    removed = true;
                } catch (Exception ignored) {
                }
            }
        }
        if (removed) {
            try {
                Thread.sleep(200L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void removeGroup(String iface) {
        try {
            wpaCli("p2p_group_remove", iface);
        } catch (Exception ignored) {
        }
    }

    /**  建组并等动作守护进程写回 P2P-GROUP-STARTED 那一行。 */
    private static String addGroup(int frequencyMhz) throws IOException {
        CmdResult result = frequencyMhz > 0
            ? wpaCli("p2p_group_add", "freq=" + frequencyMhz)
            : wpaCli("p2p_group_add");
        String output = result.output.trim();
        if (result.code != 0 || output.contains("FAIL") || !output.contains("OK")) {
            throw new IOException("p2p_group_add 失败：" + output);
        }
        long deadline = System.currentTimeMillis() + GROUP_WAIT_MS;
        while (System.currentTimeMillis() < deadline) {
            String event = findGroupEvent();
            if (event != null) return event;
            try {
                Thread.sleep(100L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("等待组事件被中断");
            }
        }
        throw new IOException("没有等到 P2P-GROUP-STARTED");
    }

    private static String findGroupEvent() throws IOException {
        File log = new File(ACTION_LOG);
        if (!log.isFile()) return null;
        String content = readAll(ACTION_LOG, 16384);
        for (String line : content.split("\n")) {
            if (line.contains("P2P-GO-NEG-FAILURE")) throw new IOException("直连组协商失败：" + line.trim());
            if (line.contains("P2P-GROUP-STARTED")) return line;
        }
        return null;
    }

    private static CmdResult wpaCli(String... args) throws IOException {
        String[] command = new String[args.length + 5];
        command[0] = WPA_CLI;
        command[1] = "-p";
        command[2] = SOCKET_DIR;
        command[3] = "-i";
        command[4] = P2P_IFACE;
        System.arraycopy(args, 0, command, 5, args.length);
        return run(command);
    }

    private static void waitForInterface(String ifname, long timeoutMillis) throws IOException {
        File dir = new File("/sys/class/net/" + ifname);
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (!dir.exists()) {
            if (System.currentTimeMillis() >= deadline) throw new IOException("直连组网卡没出现：" + ifname);
            try {
                Thread.sleep(100L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("等待直连组网卡时被中断");
            }
        }
    }

    private static void ensureAddress(String iface) throws IOException {
        CmdResult added = run(IP_BIN, "addr", "add", LOCAL_IP_PREFIX, "dev", iface);
        if (added.code == 0) return;
        CmdResult check = run(IP_BIN, "-4", "addr", "show", "dev", iface);
        if (check.output.contains(LOCAL_IP + "/")) return;
        throw new IOException("给直连组网卡加地址失败（" + added.code + "）：" + added.output.trim());
    }

    private static void writeJson(File file, JSONObject object) throws IOException {
        File parent = file.getParentFile();
        if (parent == null || !parent.isDirectory()) throw new IOException("应用私有目录不存在");
        byte[] data = object.toString().getBytes(StandardCharsets.UTF_8);
        try (FileOutputStream out = new FileOutputStream(file, false)) {
            out.write(data);
        }
        setMode(file, 0644);
    }

    private static void writeError(File file, String error) {
        try {
            JSONObject out = new JSONObject();
            out.put("ok", false);
            out.put("error", error == null ? "" : error);
            writeJson(file, out);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 结果文件在应用的私有目录里（别的应用进不去），文件本身要让应用进程能读。正常用 chmod；没有 chmod 时退到
     * 框架的 android.system.Os.chmod。
     */
    private static void setMode(File file, int mode) throws IOException {
        String path = file.getAbsolutePath();
        try {
            CmdResult r = run("chmod", Integer.toOctalString(mode), path);
            if (r.code == 0) return;
        } catch (Exception ignored) {
        }
        try {
            Class<?> os = Class.forName("android.system.Os");
            os.getMethod("chmod", String.class, int.class).invoke(null, path, mode);
            return;
        } catch (Throwable ignored) {
        }
        throw new IOException("改不了文件权限：" + path);
    }

    private static CmdResult run(String... command) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectErrorStream(true);
        Process process = builder.start();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = process.getInputStream()) {
            byte[] buffer = new byte[1024];
            int n;
            while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
        }
        int code;
        try {
            code = process.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("系统命令被中断");
        }
        return new CmdResult(code, new String(out.toByteArray(), StandardCharsets.UTF_8));
    }

    private static void runStrict(String... command) throws IOException {
        CmdResult r = run(command);
        if (r.code != 0) throw new IOException(command[0] + " 失败（" + r.code + "）：" + r.output.trim());
    }

    private static String readTrim(String path) {
        try {
            return readAll(path, 256).trim();
        } catch (Exception e) {
            return "";
        }
    }

    private static String readAll(String path, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[1024];
        try (InputStream in = new FileInputStream(path)) {
            int n;
            while (out.size() < limit && (n = in.read(buffer)) > 0) {
                out.write(buffer, 0, Math.min(n, limit - out.size()));
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static int parseInt(String text, int fallback) {
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static boolean isBlank(String text) {
        return text == null || text.trim().isEmpty();
    }

    private static String describe(Throwable t) {
        return t.getClass().getSimpleName() + (t.getMessage() == null ? "" : "：" + t.getMessage());
    }

    private static String sanitize(String text) {
        if (text == null) return "";
        return text.replace('\n', ' ').replace('\r', ' ').replace('|', '/');
    }

    private static final class CmdResult {
        final int code;
        final String output;

        CmdResult(int code, String output) {
            this.code = code;
            this.output = output;
        }
    }

    private static final class Failure extends Exception {
        final String status;

        Failure(String status, String message) {
            super(message);
            this.status = status;
        }
    }
}
