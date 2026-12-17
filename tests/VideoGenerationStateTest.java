package dev.denver.dressroomadvanced;

/** Unit tests for the deterministic VideoGenerationState machine. */
public final class VideoGenerationStateTest {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    public static void main(String[] args) {
        VideoGenerationState sm = new VideoGenerationState();
        check(sm.snapshot().state() == VideoGenerationState.State.IDLE, "Initial state must be IDLE");

        // Happy path: IDLE -> SOURCE_SELECTED -> VALIDATING -> CACHE_LOOKUP -> GENERATING -> PARTIALLY_READY -> READY -> APPLIED
        var s1 = sm.selectSource("abc123");
        long j1 = s1.jobId();
        check(s1.state() == VideoGenerationState.State.SOURCE_SELECTED, "Expected SOURCE_SELECTED");
        check(sm.transition(j1, VideoGenerationState.State.VALIDATING, "checking"), "VALIDATING failed");
        check(sm.transition(j1, VideoGenerationState.State.CACHE_LOOKUP, "lookup"), "CACHE_LOOKUP failed");
        check(sm.transition(j1, VideoGenerationState.State.GENERATING, "start"), "GENERATING failed");
        check(!sm.snapshot().previewReady(), "Preview shoul›İ™H™XYHY]ŠNÂˆÚXÚÊÛKœ›ÙÜ™\ÜÊŒKKLKYJK‘š\œİ™]šY]È›ÙÜ™\ÜÈÚİ[İXØÙYYŠNÂˆÚXÚÊÛKœÛ˜\Úİ

Kœİ]J
HOHšY[ÑÙ[™\˜][Û”İ]K”İ]K”T•PSWÔ‘PQK‘^XİYT•PSWÔ‘PQHŠNÂˆÚXÚÊÛKœÛ˜\Úİ

Kœ™]šY]Ô™XYJ
K”™]šY]È]\İ™H™XYHY\ˆš\œİœ˜[YHŠNÂˆÚXÚÊÛK˜[œÚ][ÛŠŒKšY[ÑÙ[™\˜][Û”İ]K”İ]K”‘PQK™Û™HŠK”‘PQH˜Z[YŠNÂˆÚXÚÊÛKœ›Û[İP\YY
ŒJKœ›Û[İP\YYÚİ[İXØÙYYœ›ÛH‘PQHŠNÂˆÚXÚÊÛKœÛ˜\Úİ

Kœİ]J
HOHšY[ÑÙ[™\˜][Û”İ]K”İ]KTQQ‘^XİYTQQŠNÂ‚ˆËÈÛİ\˜ÙH™\XÙ[Y[Ø[˜Ù[ËÜİ\\œÙY\Èİ[HÛÜšÙ\ˆ™\İ[Âˆ˜\ˆÌˆHÛKœÙ[XİÛİ\˜ÙJ™YMˆŠNÂˆÛ™ÈŒˆHÌ‹š›Ø’Y

NÂˆÚXÚÊŒˆˆŒK’›ØˆQ]\İ[Û›İÛšXØ[H[˜Ü™X\ÙHŠNÂˆÚXÚÊ\ÛK˜[œÚ][ÛŠŒKšY[ÑÙ[™\˜][Û”İ]K”İ]K”‘PQKœİ[HŠK”İ[H›Øˆ˜[œÚ][Ûˆ]\İ™H™Z™XİYŠNÂˆÚXÚÊ\ÛKœ›ÙÜ™\ÜÊŒKLLLYJK”İ[H›Øˆ›ÙÜ™\ÜÈ]\İ™H™Z™XİYŠNÂˆÚXÚÊ\ÛK›X]Ú\ÊŒK˜X˜ÌLŒÈŠK”İ[H›Øˆ]\İ›İX]ÚŠNÂˆÚXÚÊÛK›X]Ú\ÊŒ‹™YMˆŠKİ\œ™[›Øˆ]\İX]ÚŠNÂ‚ˆËÈ[˜[YÙ[ÛY]H[™[™ÂˆÚXÚÊÛK˜[œÚ][ÛŠŒ‹šY[ÑÙ[™\˜][Û”İ]K”İ]K•SQUS‘ËˆŠK•SQUS‘ÈŒˆ˜Z[YŠNÂˆÚXÚÊÛK˜[œÚ][ÛŠŒ‹šY[ÑÙ[™\˜][Û”İ]K”İ]K’S•SQÑÑSÓQU–Kœ›İ]YŠK’S•SQÑÑSÓQU–H˜Z[YŠNÂˆÚXÚÊÛKœÛ˜\Úİ

Kœİ]J
Kš\Õ\›Z[˜[

K’S•SQÑÑSÓQU–H]\İ™H\›Z[˜[ŠNÂˆÚXÚÊ\ÛKœÛ˜\Úİ

Kœ™]šY]Ô™XYJ
K”™]šY]È]\İ™H˜[ÙHY\ˆ[˜[YÙ[ÛY]HŠNÂˆÚXÚÊ\ÛKœ›Û[İP\YY
ŒŠKØ[››İ›Û[İHS•SQÑÑSÓQU–HŠNÂ‚ˆËÈØ[˜Ù[][Ûˆ	ˆ™XÛİ™\Bˆ˜\ˆÌÈHÛKœÙ[XİÛİ\˜ÙJ™ÚMÎHŠNÂˆÛ™ÈŒÈHÌËš›Ø’Y

NÂˆÚXÚÊÛK˜[œÚ][ÛŠŒËšY[ÑÙ[™\˜][Û”İ]K”İ]K•SQUS‘ËˆŠK•SQUS‘ÈŒÈ˜Z[YŠNÂˆÚXÚÊÛK˜Ø[˜Ù[
ŒË\Ù\ˆİÚ]ÚYŠKØ[˜Ù[˜Z[YŠNÂˆÚXÚÊÛKœÛ˜\Úİ

Kœİ]J
HOHšY[ÑÙ[™\˜][Û”İ]K”İ]KĞSÑSQ‘^XİYĞSÑSQŠNÂˆÚXÚÊ\ÛK˜[œÚ][ÛŠŒËšY[ÑÙ[™\˜][Û”İ]K”İ]K”‘PQKš[YØ[ŠK’[YØ[ĞSÑSQO”‘PQH]\İ˜Z[ŠNÂ‚ˆŞ\İ[K›İ]œš[Š”TÔÎˆ]\›Z[š\İXÈÙ[™\˜][Ûˆİ]HXXÚ[™Kİ[KZ›Øˆ™Z™Xİ[Û‹\X[™]šY]ËÙ[ÛY]H	ˆØ[˜Ù[][ÛˆŠNÂˆBŸB