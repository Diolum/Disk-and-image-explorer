package fr.diolum.diskimage;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.util.List;

/**
 * An encrypted volume still locked (encrypted APFS, BitLocker): it takes the place of a file system in the
 * list, with no contents, until its password or key is given.
 */
abstract class LockedFs extends FileSystem {

    /** What an unlock yields: the readable file system, and the decrypted image of the volume if there is one. */
    static final class Opened {
        final FileSystem fs;
        final DiskImage own;
        final String kind;
        /** A detail worth noting (encryption method...), or null. */
        final String note;

        Opened(FileSystem fs, DiskImage own, String kind, String note) {
            this.fs = fs;
            this.own = own;
            this.kind = kind;
            this.note = note;
        }
    }

    /** The sentence that says what to enter (password, recovery key...). */
    abstract String prompt();

    /** Something useful for entering it (password hint, identifier of the expected key), or null. */
    abstract String hint();

    /** The reason this volume cannot be unlocked here, or null. */
    abstract String refusal();

    /** Unlocks with a typed password or key. Throws an IOException if it is rejected. */
    abstract Opened unlock(char[] secret) throws IOException;

    /** True if the volume has a key-file protector (BitLocker .BEK). */
    boolean acceptsKeyFile() { return false; }

    /** True if a key file can be offered for this volume, even without knowing in advance whether it has that protector. */
    boolean offersKeyFile() { return acceptsKeyFile(); }

    /** Unlocks with a key file. */
    Opened unlock(File keyFile) throws IOException { throw new IOException(Lang.t("ce volume ne se déverrouille pas avec un fichier de clé")); }

    /** Unlocks without asking anything when the volume allows it (protection suspended); null otherwise. */
    Opened unlockFree() { return null; }

    @Override public Entry root() { return new Entry(this, "", "/", 'd', 0, 0, -1, 0, 0, 1, 0, null, -1, null); }

    @Override public List<Entry> list(Entry dir) throws IOException {
        throw new IOException(Lang.t("volume chiffré (") + typeName() + Lang.t(") : mot de passe ou clé nécessaire"));
    }

    @Override public void copy(Entry f, OutputStream out, long max) throws IOException { throw new IOException(Lang.t("volume chiffré")); }

    @Override public long usedBytes() { return 0; }
}
