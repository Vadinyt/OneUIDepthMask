package dev.denver.dressroomadvanced;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.zip.*;

/** Verifies backward compatibility with schema-1 packs, schema-2 scaled packs, and corrupt pack rejection. */
public final class MaskPackCompatTest {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    private static byte[] minimalRgbaPng(int w, int h) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[] {(byte) 137, 80, 78, 71, 13, 10, 26, 10});
        ByteArrayOutputStream ihdr = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(ihdr);
        d.writeInt(w);
        d.writeInt(h);
        d.writeByte(8); // bit depth
        d.writeByte(6); // RGBA color type
        d.writeByte(0);
        d.writeByte(0);
        d.writeByte(0);
        byte[] ihdrBytes = ihdr.toByteArray();
        DataOutputStream frame = new DataOutputStream(out);
        frame.writeInt(ihdrBytes.length);
        out.write("IHDR".getBytes(StandardCharsets.US_ASCII));
        out.write(ihdrBytes);
        frame.writeInt(0); // dummy CRC for header-only unit test
        frame.writeInt(0);
        out.write("IEND".getBytes(StandardCharsets.US_ASCII));
        frame.writeInt(0);
        return out.toByteArray();
    }

    private static File writePack(String manifest, String timeline, byte[] png) throws IOException {
        File f = File.createTempFile("maskpack-test-", ".zip");
        f.deleteOnExit();
        try (ZipOutputStream z = new ZipOutputStream(new FileOutputStream(f))) {
            z.putNextEntry(new ZipEntry("manifest.properties"));
            z.write(manifest.getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
            z.putNextEntry(new ZipEntry("timeline.tsv"));
            z.write(timeline.getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
            z.putNextEntry(new ZipEntry("masks/0.png"));
            z.write(png);
            z.closeEntry();
        }
        return f;
    }

    public static void main(String[] args) throws Exception {
        String sha = "0".repeat(64);
        // 1. Schema-1 backward compatibility
        File s1 = writePack(
                "schema=1\nsha256=" + sha + "\nwidth=1080\nheight=1920\ndurationUs=2000000\ncount=1\nunique=1\n",
                "0\t0\n",
                minimalRgbaPng(1080, 1920));
        try (VideoMaskPack pack = new VideoMaskPack(s1)) {
            check(pack.schema == 1, "Expected schema 1");
            check(pack.maskWidth == 1080 && pack.maskHeight == 1920, "Schema 1 mask dims must match video");
            check(pack.png(0).length >= 33, "Schema 1 PNG must validate");
            int[] crop = pack.mapCropToMask(100, 0, 980, 1920);
            check(crop != null && crop[0] == 100 && crop[2] == 980, "Schema 1 crop must be identity");
        }

        // 2. Schema-2 scaled mask support
        File s2 = writePack(
                "schema=2\nsha256=" + sha + "\nwidth=1080\nheight=1920\nmaskWidth=405\nmaskHeight=720\ndurationUs=2000000\ncount=1\nunique=1\n",
                "0\t0\n",
                minimalRgbaPng(405, 720));
        try (VideoMaskPack pack = new VideoMaskPack(s2)) {
            check(pack.schema == 2, "Expected schema 2");
            check(pack.maskWidth == 405 && pack.maskHeight == 720, "Schema 2 mask dims mismatch");
            check(pack.png(0).length >= 33, "Schema 2 PNG must validate");
            int[] crop = pack.mapCropToMask(0, 0, 1080, 1920);
            check(crop != null && crop[0] == 0 && crop[1] == 0 && crop[2] == 405 && crop[3] == 720, "Schema 2 full crop mismatch");
            int[] sub = pack.mapCropToMask(108, 0, 972, 1920);
            check(sub != null && sub[0] >= 39 && sub[0] <= 41 && sub[2] >= 364 && sub[2] <= 366, "Schema 2 scaled crop mismatch");
        }

        // 3. Corrupt pack rejection
        File bad = File.createTempFile("maskpack-corrupt-", ".zip");
        bad.deleteOnExit();
        try (FileOutputStream out = new FileOutputStream(bad)) {
            out.write("not a zip".getBytes(StandardCharsets.UTF_8));
        }
        boolean rejected = false;
        try (VideoMaskPack pack = new VideoMaskPack(bad)) {
            check(false, "Corrupt pack must fail");
        } catch (IOException expected) {
            rejected = true;
        }
        check(rejected, "Expected IOException for corrupt pack");

        System.out.println("PASS: schema-1 backward compat, schema-2 scaled crop mapping, corrupt pack rejection");
    }
}
