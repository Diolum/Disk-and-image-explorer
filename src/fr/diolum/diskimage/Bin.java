package fr.diolum.diskimage;

import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Little-endian integer reads and a few small formatting helpers. */
final class Bin {
    private Bin() { }

    static int u8(byte[] b, int o) { return b[o] & 0xFF; }

    static int u16(byte[] b, int o) { return (b[o] & 0xFF) | (b[o + 1] & 0xFF) << 8; }

    static int i32(byte[] b, int o) {
        return (b[o] & 0xFF) | (b[o + 1] & 0xFF) << 8 | (b[o + 2] & 0xFF) << 16 | (b[o + 3] & 0xFF) << 24;
    }

    static long u32(byte[] b, int o) { return i32(b, o) & 0xFFFFFFFFL; }

    static long u64(byte[] b, int o) { return u32(b, o) | u32(b, o + 4) << 32; }

    static void p16(byte[] b, int o, int v) {
        b[o] = (byte) v;
        b[o + 1] = (byte) (v >>> 8);
    }

    static void p32(byte[] b, int o, long v) {
        b[o] = (byte) v;
        b[o + 1] = (byte) (v >>> 8);
        b[o + 2] = (byte) (v >>> 16);
        b[o + 3] = (byte) (v >>> 24);
    }

    static void p64(byte[] b, int o, long v) {
        p32(b, o, v & 0xFFFFFFFFL);
        p32(b, o + 4, v >>> 32);
    }

    static int u16be(byte[] b, int o) { return (b[o] & 0xFF) << 8 | (b[o + 1] & 0xFF); }

    static long be32(byte[] b, int o) { return (long) u16be(b, o) << 16 | u16be(b, o + 2); }

    static long be64(byte[] b, int o) { return be32(b, o) << 32 | be32(b, o + 4); }

    static String latin1(byte[] b, int o, int n) { return new String(b, o, n, StandardCharsets.ISO_8859_1); }

    static String size(long n) {
        if (n < 1024) return n + Lang.t(" o");
        double v = n / 1024.0;
        String[] u = { Lang.t("Ko"), Lang.t("Mo"), Lang.t("Go"), Lang.t("To") };
        int i = 0;
        while (v >= 1024 && i < u.length - 1) { v /= 1024; i++; }
        return String.format(Lang.locale(), v < 10 ? "%.2f %s" : v < 100 ? "%.1f %s" : "%.0f %s", v, u[i]);
    }

    static String date(long seconds) {
        if (seconds <= 0) return "";
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date(seconds * 1000L));
    }
}
