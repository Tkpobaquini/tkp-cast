package com.tkpverse.cast

/**
 * Modos de operación soportados por TKP Cast.
 *
 * - [PLAYER]: flujo original intacto (compartir pantalla con MediaProjection, solo video H.264).
 * - [CASTER]: cabina con cámara (720p @ 30fps, H.264) + micrófono y feed del juego.
 * - [CO_CASTER]: cabina solo voz (únicamente micrófono) y feed del juego.
 */
enum class CastMode(
    val id: String,
    val cameraTrackName: String?,
    val micTrackName: String?,
) {
    PLAYER(
        id = "player",
        cameraTrackName = null,
        micTrackName = null,
    ),
    CASTER(
        id = "caster",
        cameraTrackName = "caster_camera",
        micTrackName = "caster_mic",
    ),
    CO_CASTER(
        id = "co_caster",
        cameraTrackName = null,
        micTrackName = "co_caster_mic",
    );

    val requiresMediaProjection: Boolean
        get() = this == PLAYER

    val usesCamera: Boolean
        get() = this == CASTER

    val usesMicrophone: Boolean
        get() = this == CASTER || this == CO_CASTER

    val isBoothMode: Boolean
        get() = this == CASTER || this == CO_CASTER

    companion object {
        fun fromQueryParam(raw: String?): CastMode? {
            return when (raw?.trim()?.lowercase()) {
                "player", "jugador", "screen", "screen_share" -> PLAYER
                "caster", "narrador" -> CASTER
                "co_caster", "co-caster", "cocaster", "voice", "solo_voz" -> CO_CASTER
                else -> null
            }
        }

        fun fromIntentValue(raw: String?): CastMode {
            return fromQueryParam(raw) ?: PLAYER
        }
    }
}
