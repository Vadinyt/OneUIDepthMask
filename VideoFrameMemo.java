package dev.denver.dressroomadvanced;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.LinkedHashMap;

/** Confined to the broker's single generation worker. Only real detector outputs enter the memo. */
final class VideoFrameMemo {
    private final LinkedHashMap<String, byte[]> masks = new LinkedHashMap<>(128, 0.75f, true);
    private final int limit;
    private int used;
    private final ByteBuffer scratch = ByteBuffer.allocate(16384);
    VideoFrameMemo(int limit) { this.limit = limit; }

    String key(String backend, int w, int h, int[] pixels) throws Exception {
        if (w <= 0 || h <= 0 || (long) w * h != pixels.length) throw new IllegalArgumentException();
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        scratch.clear();
        for (int pixel : pixels) {
            scratch.putInt(pixel);
            if (!scratch.hasRemaining()) {
                digest.update(scratch.array());
                scratch.clear();
            }
        }
        digest.update(scratch.array(), 0, scratch.position());
        return backend + "/" + w + "x" + h + "/" +
                java.util.Base64.getEncoder().encodeToString(digest.digest());
    }

    byte[] get(String key) { return masks.get(key); }
    void put(String key, byte[] png) {
        if (png.length > limit || png.length == 0) return;
        byte[] old = masks.put(key, png);
        used += png.length - (old == null ? 0 : old.length);
        while (used > limit || masks.size() > 242) {
            used -= masks.remove(masks.keySet().iterator().next()).length;
        }
    }

    static boolean canRecover(String marker, boolean checkpoint) {
        return "in_progress".equals(marker) || (checkpoint && "restarted_once".equals(marker));
    }
}
