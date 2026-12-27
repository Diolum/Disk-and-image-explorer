package fr.diolum.diskimage;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A CD audio track, shown as a folder holding one WAV file. CD audio is 16-bit stereo PCM at 44,100 Hz,
 * 2352 bytes per sector, so all it takes is a WAV header in front of the raw sector data.
 */
public final class AudioFs extends FileSystem {
    private static final int SECTOR = 2352;
    private final OpticalDisc disc;
    private final OpticalDisc.Track track;
    private final String fileName;

    AudioFs(OpticalDisc disc, OpticalDisc.Track track) {
        this.disc = disc;
        this.track = track;
        fileName = String.format("piste%02d.wav", track.number);
    }

    private long pcmBytes() { return track.sectors * SECTOR; }

    @Override public String typeName() { return "audio"; }

    @Override public long usedBytes() { return pcmBytes(); }

    @Override public List<String[]> info() {
        List<String[]> l = new ArrayList<String[]>();
        long s = track.sectors / 75;
        l.add(new String[] { Lang.t("Piste"), "audio, " + track.number });
        l.add(new String[] { Lang.t("Durée"), String.format("%d min %02d s", s / 60, s % 60) });
        l.add(new String[] { Lang.t("Début sur le disque"), Lang.t("secteur ") + track.startLba });
        return l;
    }

    @Override public Entry root() {
        return new Entry(this, "", "/", 'd', 0, 0, -1, 0, 0, 1, 0, null, -1, null);
    }

    @Override public List<Entry> list(Entry dir) {
        if (!dir.path.equals("/")) return Collections.emptyList();
        List<Entry> l = new ArrayList<Entry>();
        l.add(new Entry(this, fileName, "/" + fileName, '-', 44 + pcmBytes(), 0, -1, 0, 0, 1, track.number, null, -1, track));
        return l;
    }

    private static void le(byte[] b, int o, long v, int n) {
        for (int i = 0; i < n; i++) b[o + i] = (byte) (v >> (8 * i));
    }

    @Override public void copy(Entry file, OutputStream out, long max) throws IOException {
        if (!file.isFile()) throw new IOException(Lang.t("ce n'est pas un fichier : ") + file.path);
        long data = pcmBytes(), total = Math.min(44 + data, max);
        byte[] h = new byte[44];
        System.arraycopy("RIFF".getBytes("US-ASCII"), 0, h, 0, 4);
        le(h, 4, 36 + data, 4);
        System.arraycopy("WAVEfmt ".getBytes("US-ASCII"), 0, h, 8, 8);
        le(h, 16, 16, 4);
        le(h, 20, 1, 2);            // PCM
        le(h, 22, 2, 2);            // stereo
        le(h, 24, 44100, 4);
        le(h, 28, 44100 * 4, 4);
        le(h, 32, 4, 2);
        le(h, 34, 16, 2);
        System.arraycopy("data".getBytes("US-ASCII"), 0, h, 36, 4);
        le(h, 40, data, 4);
        out.write(h, 0, (int) Math.min(44, total));
        // With a sub-channel (2448 bytes per sector), the last 96 bytes of each sector are dropped.
        byte[] buf = new byte[track.sectorSize * 256];
        long written = 44;
        for (long s = 0; s < track.sectors && written < total; s += 256) {
            int n = (int) Math.min(256, track.sectors - s);
            long whole = Math.min((long) n * SECTOR, total - written);
            if (before(out, whole)) {
                written += whole;
                continue;
            }
            disc.readRaw(track, s * track.sectorSize, buf, 0, n * track.sectorSize);
            for (int i = 0; i < n && written < total; i++) {
                int w = (int) Math.min(SECTOR, total - written);
                out.write(buf, i * track.sectorSize, w);
                written += w;
            }
        }
    }
}
