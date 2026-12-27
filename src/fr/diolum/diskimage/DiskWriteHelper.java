package fr.diolum.diskimage;

import java.io.File;
import java.io.IOException;

/**
 * Writes an image to a disk with administrator rights and no window (macOS, Linux): the program sends the sectors through
 * two named pipes that only its user can open. The disk was chosen, checked and confirmed in the main window; this helper
 * writes to that one only, and stops with the writing.
 */
public final class DiskWriteHelper {
    private DiskWriteHelper() { }

    public static void main(String[] args) throws IOException {
        if (args.length != 2 || !args[1].matches("/dev/(r?disk\\d+|sd[a-z]+|nvme\\d+n\\d+|mmcblk\\d+|vd[a-z]+|hd[a-z]+|xvd[a-z]+|loop\\d+)")) {
            System.err.println(Lang.t("demande refusée : ") + (args.length > 1 ? args[1] : ""));
            System.exit(2);
        }
        DiskWriter.serve(new File(args[0]), args[1]);
    }
}
