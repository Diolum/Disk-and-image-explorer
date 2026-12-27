package fr.diolum.diskimage;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A raw image split across several files: disk.001, disk.002... (or .01, .02...). */
final class Split {
    private Split() { }

    static DiskImage probe(File f) throws IOException {
        Matcher m = Pattern.compile("(.*\\.)(0*)1").matcher(f.getName());
        if (!m.matches()) return null;
        int width = m.group(2).length() + 1;
        List<DiskImage> parts = new ArrayList<DiskImage>();
        for (int i = 1; i < 100000; i++) {
            String n = String.format("%s%0" + width + "d", m.group(1), i);
            File p = Input.file(f.getParentFile(), n);
            if (!p.isFile()) break;
            parts.add(new DiskImage.Raw(p, 0, p.length()));
        }
        if (parts.size() < 2) {
            for (DiskImage d : parts) d.close();
            return null;
        }
        Vmdk.Multi multi = new Vmdk.Multi(f.getName(), parts);
        multi.kind = Lang.t("image brute");
        return multi;
    }
}
