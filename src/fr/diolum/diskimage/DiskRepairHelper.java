package fr.diolum.diskimage;

import java.io.File;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

/**
 * Applies a repair plan to a computer disk with administrator rights and no window (macOS, Linux). The program's
 * main window stays the user's; when it cannot write to the disk itself, it saves the plan to a file, starts this
 * helper through the system's password prompt, and this helper unmounts the disk, writes the sectors, flushes, and
 * runs the file-system checks. It writes only the plan it is given, and reports each step on its output.
 *
 * The plan was built and shown to the user in the main program, the backup image was already saved there, and the
 * user confirmed by typing the disk's name. This helper performs that confirmed plan and nothing else.
 */
public final class DiskRepairHelper {
    private DiskRepairHelper() { }

    public static void main(String[] args) throws java.io.UnsupportedEncodingException {
        final PrintStream out = new PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), true, "UTF-8");
        if (args.length < 1) {
            out.println("ERREUR: " + Lang.t("plan de réparation manquant"));
            System.exit(2);
        }
        try {
            Repair r = Repair.deserialize(new File(args[0]));
            r.applyDirect(new Repair.Log() {
                @Override public void step(String message) { out.println(message); }

                @Override public boolean cancelled() { return false; }
            });
            out.println("OK");
        } catch (Exception e) {
            out.println("ERREUR: " + (e.getMessage() == null ? e.toString() : e.getMessage()));
            System.exit(1);
        }
    }
}
