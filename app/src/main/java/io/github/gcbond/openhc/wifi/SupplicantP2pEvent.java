package io.github.gcbond.openhc.wifi;

import java.util.ArrayList;
import java.util.List;

/**
 * 解析 wpa_supplicant 控制接口的事件行。纯 Java、不依赖安卓类，方便单测。
 *
 * <p>直连组建好后 wpa_supplicant 会在 P2P 设备的控制口上发：
 * {@code <3>P2P-GROUP-STARTED <ifname> GO ssid="..." freq=<MHz> [psk=<64位hex>] [passphrase="..."] go_dev_addr=<MAC>}。
 * 这里只取建直连组需要的那几个字段。
 */
public final class SupplicantP2pEvent {
    public static final class Group {
        public final String ifname;
        public final String role;
        public final String ssid;
        public final int frequencyMhz;
        public final String passphrase;
        public final String psk;
        public final String goDeviceAddress;

        Group(String ifname, String role, String ssid, int frequencyMhz,
              String passphrase, String psk, String goDeviceAddress) {
            this.ifname = ifname;
            this.role = role;
            this.ssid = ssid;
            this.frequencyMhz = frequencyMhz;
            this.passphrase = passphrase;
            this.psk = psk;
            this.goDeviceAddress = goDeviceAddress;
        }
    }

    private SupplicantP2pEvent() {
    }

    /** 解析 P2P-GROUP-STARTED；不是这个事件，或缺组名、频率、网卡名时返回 null。 */
    public static Group parseGroupStarted(String line) {
        if (line == null) return null;
        int at = line.indexOf("P2P-GROUP-STARTED");
        if (at < 0) return null;
        String rest = line.substring(at + "P2P-GROUP-STARTED".length()).trim();
        List<String> tokens = tokenize(rest);
        if (tokens.size() < 2) return null;
        String ifname = tokens.get(0);
        String role = tokens.get(1);
        String ssid = null;
        String passphrase = null;
        String psk = null;
        String goDeviceAddress = null;
        int frequencyMhz = 0;
        for (int i = 2; i < tokens.size(); i++) {
            String token = tokens.get(i);
            int eq = token.indexOf('=');
            if (eq <= 0) continue;
            String key = token.substring(0, eq);
            String value = unquote(token.substring(eq + 1));
            if ("ssid".equals(key)) {
                ssid = value;
            } else if ("freq".equals(key)) {
                try {
                    frequencyMhz = Integer.parseInt(value);
                } catch (NumberFormatException ignored) {
                    // 坏值按没读到处理。
                }
            } else if ("passphrase".equals(key)) {
                passphrase = value;
            } else if ("psk".equals(key)) {
                psk = value;
            } else if ("go_dev_addr".equals(key)) {
                goDeviceAddress = value;
            }
        }
        if (ifname.isEmpty() || ssid == null || ssid.isEmpty() || frequencyMhz <= 0) return null;
        return new Group(ifname, role, ssid, frequencyMhz, passphrase, psk, goDeviceAddress);
    }

    /**
     * 去掉 wpa_supplicant 控制口消息的前缀：有的消息带 {@code IFNAME=<接口>}，事件还带 {@code <level>}。
     * 命令的 OK/FAIL 回复没有前缀。
     */
    public static String stripPrefix(String line) {
        if (line == null) return "";
        String s = line.trim();
        if (s.startsWith("IFNAME=")) {
            int sp = s.indexOf(' ');
            if (sp > 0) s = s.substring(sp + 1).trim();
        }
        if (s.startsWith("<")) {
            int gt = s.indexOf('>');
            if (gt > 0) s = s.substring(gt + 1).trim();
        }
        return s;
    }

    private static List<String> tokenize(String text) {
        List<String> out = new ArrayList<>();
        int i = 0;
        int n = text.length();
        while (i < n) {
            while (i < n && text.charAt(i) == ' ') i++;
            if (i >= n) break;
            StringBuilder b = new StringBuilder();
            boolean quoted = false;
            while (i < n) {
                char c = text.charAt(i);
                if (c == '\\' && i + 1 < n) {
                    b.append(c).append(text.charAt(i + 1));
                    i += 2;
                    continue;
                }
                if (c == '"') {
                    quoted = !quoted;
                    b.append(c);
                    i++;
                    continue;
                }
                if (c == ' ' && !quoted) break;
                b.append(c);
                i++;
            }
            out.add(b.toString());
        }
        return out;
    }

    private static String unquote(String text) {
        String s = text;
        if (s.length() >= 2 && s.charAt(0) == '"' && s.charAt(s.length() - 1) == '"') {
            s = s.substring(1, s.length() - 1);
        }
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char next = s.charAt(i + 1);
                if (next == '"' || next == '\\') {
                    b.append(next);
                    i++;
                    continue;
                }
            }
            b.append(c);
        }
        return b.toString();
    }
}
