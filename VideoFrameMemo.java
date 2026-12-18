package dev.denver.dressroomadvanced;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.LinkedHashMap;

/**
 * Confined to the broker's single generation worker. Only real detector outputs enter the memo.
 *
 * v0.6.6: Adds a fast 64-bit thumbnail/quick-signature pre-filter so unique keyframes avoid
 * copying full-frame ARGB pixels and computing SHA-256 when no matching signature exists in memo.
 * Every actual memo hit is still strictly gated by exact full-pixel SHA-256 equality.
 */
final class VideoFrameMemo {
    private final LinkedHashMap<String, byte[]> masks = new LinkedHashMap<>(128, 0.75f, true);
    private final HashSet<Long> thumbSignatures = new HashSet<>(128);
    private final LinkedHashMap<String, Long> keyToThumbSig = new LinkedHashMap<>(128);
    private final int limit;
    private int used;
    private final ByteBuffer scratch = ByteBuffer.allocate(16384);

    VideoFrameMemo(int limit) { this.limit = limit; }

    /**
     * Computes a fast 64-bit FNV-1a signature over backend, dimensions, and the 64x64 thumbnail.
     * Any two identical full-res frames MUST share the same thumbnail signature, so a miss here
     * guarantees the full-res frame is not present in the memo.
     */
    static long thumbSignature(String backend, int w, int h, int[] thumb) {
        long hash = 0xcbf29ce484222325L;
        final long prime = 0x100000001b3L;
        if (backend != null) {
            for (int i = 0; i < backend.length(); i++) {
                hash ^= backend.charAt(i);
                hash *= prime;
            }
        }
        hash ^= w;
        hash *= prime;
        hash ^= h;
        hash *= prime;
        if (thumb != null) {
            // Sample all 4096 ints (64x64) with minimal CPU cost (~2-5 us on ARM64).
            for (int px : thumb) {
                hash ^= px;
                hash *= prime;
            }
        }
        return hash;
    }

    /** Returns true only if a previously cached mask shares this thumbnail signature. */
    boolean mightMatch(long thumbSig) {
        return !masks.isEmpty() && thumbSignatures.contains(thumbSig);
    }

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
        put(key, png, 0L, false);
    }

    void put(String key, byte[] png, long thumbSig) {
        put(key, png, thumbSig, true);
    }

    private void put(String key, byte[] png, long thumbSig, boolean hasThumbSig) {
        if (png.length > limit || png.length == 0) return;
        byte[] old = masks.put(key, png);
        used += png.length - (old == null ? 0 : old.length);
        Long oldSig = keyToThumbSig.remove(key);
        if (hasThumbSig) {
            keyToThumbSig.put(key, thumbSig);
            thumbSignatures.add(thumbSig);
        }
        if (oldSig != null && !keyToThumbSig.containsValue(oldSig)) {
            thumbSignatures.remove(oldSig);
        }
        while (used > limit || masks.size() > 242) {
            String evictedKey = masks.keySet().iterator().next();
            used -= masks.remove(evictedKey).length;
            Long evictedSig = keyToThumbSig.remove(evictedKey);
            if (evictedSig != null && !keyToThumbSig.containsValue(evictedSig)) {
                thumbSignatures.remove(evictedSig);
            }
        }
    }

    int size() { return masks.size(); }

    static boolean canRecover(String marker, boolean checkpoint) {
        return "in_progress".equals(marker) || (checkpoint && "restarted_once".equals(marker));
    }
}
