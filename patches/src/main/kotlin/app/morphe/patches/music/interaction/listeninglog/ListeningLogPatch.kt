/*
 * Copyright 2026 nullrender.
 * Part of an unofficial fork of MorpheApp/morphe-patches.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.music.interaction.listeninglog

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.getFreeRegisterProvider
import app.morphe.patches.music.misc.extension.sharedExtensionPatch
import app.morphe.patches.music.misc.mediasession.addSetMetadataHook
import app.morphe.patches.music.misc.mediasession.addSetPlaybackStateHook
import app.morphe.patches.music.misc.mediasession.mediaSessionHookPatch
import app.morphe.patches.music.shared.Constants.COMPATIBILITY_YOUTUBE_MUSIC
import app.morphe.patches.music.video.information.musicVideoIdHook
import app.morphe.patches.music.video.information.musicVideoInformationPatch
import app.morphe.patches.music.video.playerresponse.Hook
import app.morphe.patches.music.video.playerresponse.addPlayerResponseMethodHook
import app.morphe.patches.music.video.playerresponse.musicPlayerResponseMethodHookPatch
import app.morphe.patches.shared.layout.returnyoutubedislike.EndpointServiceNameFingerprint
import app.morphe.patches.shared.layout.returnyoutubedislike.LikeEndpointParserFingerprint
import app.morphe.patches.shared.layout.returnyoutubedislike.RequestParameterCheckFingerprint
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction

private const val EXTENSION_CLASS =
    "Lapp/morphe/extension/music/patches/listeninglog/ListeningLogPatch;"

@Suppress("unused")
val listeningLogPatch = patch(
    name = "Listening log",
    description = "Writes each track change, playback state change, playlist context and like " +
        "to a local JSON Lines file in Android/media. Nothing is sent over the network.",
    default = false
) {
    dependsOn(
        sharedExtensionPatch,
        mediaSessionHookPatch,
        musicPlayerResponseMethodHookPatch,
        musicVideoInformationPatch
    )

    compatibleWith(COMPATIBILITY_YOUTUBE_MUSIC)

    execute {
        addSetMetadataHook("$EXTENSION_CLASS->onSetMetadata(Landroid/media/MediaMetadata;)V")
        addSetPlaybackStateHook("$EXTENSION_CLASS->onSetPlaybackState(Landroid/media/session/PlaybackState;)V")

        // The player response arrives about a minute early when the next track is preloaded,
        // so the track that actually starts playing is logged separately.
        musicVideoIdHook("$EXTENSION_CLASS->onVideoStarted(Ljava/lang/String;)V")

        // The playlist id tells where the track came from (radio, album, own playlist, ...).
        addPlayerResponseMethodHook(
            Hook.VideoIdAndPlaylistId(
                "$EXTENSION_CLASS->onPlaylistChanged(Ljava/lang/String;Ljava/lang/String;I)V"
            )
        )

        // Same anchor the Scrobbling patch uses for like, dislike and remove-like clicks.
        val endPointServiceNameField = EndpointServiceNameFingerprint
            .instructionMatches.last().fieldReference
        val videoIdField = RequestParameterCheckFingerprint
            .instructionMatches.last().fieldReference
        LikeEndpointParserFingerprint.let {
            it.method.apply {
                val matchIndex = it.instructionMatches[1].index
                val insertIndex = matchIndex + 1
                val likeEndpointTargetClassRegister =
                    getInstruction<TwoRegisterInstruction>(matchIndex).registerA
                val registerProvider = getFreeRegisterProvider(
                    insertIndex, 2,
                    likeEndpointTargetClassRegister
                )
                val endPointServiceNameRegister = registerProvider.getFreeRegister()
                val videoIdRegister = registerProvider.getFreeRegister()

                addInstructions(
                    insertIndex,
                    """
                        iget-object v$endPointServiceNameRegister, p0, $endPointServiceNameField
                        iget-object v$videoIdRegister, v$likeEndpointTargetClassRegister, $videoIdField
                        invoke-static { v$endPointServiceNameRegister, v$videoIdRegister }, $EXTENSION_CLASS->onLikeClicked(Ljava/lang/String;Ljava/lang/String;)V
                    """
                )
            }
        }
    }
}
