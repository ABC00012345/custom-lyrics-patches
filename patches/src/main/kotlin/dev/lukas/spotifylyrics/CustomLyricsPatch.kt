package dev.lukas.spotifylyrics

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.smali.ExternalLabel
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod

private const val HOOK = "Lapp/customlyrics/extension/LyricsHook;"

private val SPOTIFY = Compatibility(
    name = "Spotify",
    packageName = "com.spotify.music",
    apkFileType = ApkFileType.APK,
    appIconColor = 0x1DB954,
    targets = listOf(
        AppTarget(
            version = "9.2.8.2987",
            versionCodes = mapOf(
                app.morphe.patcher.patch.SupportedAbi.ARM64_V8A to 149442989,
            ),
        ),
    ),
)

/**
 * Returns early from Spotify's lyrics fetch when a matching custom LRC file exists.
 */
private fun MutableMethod.injectLyricsHook() {
    val originalFirstInstruction = getInstruction(0)
    addInstructionsWithLabels(
        0,
        """
            invoke-static {p1}, $HOOK->lyricsFor(Ljava/lang/String;)Ljava/lang/Object;
            move-result-object v0
            if-eqz v0, :spotify_native
            check-cast v0, Lio/reactivex/rxjava3/core/Single;
            return-object v0
        """.trimIndent(),
        ExternalLabel("spotify_native", originalFirstInstruction),
    )
}

@Suppress("unused")
val customLyricsPatch = bytecodePatch(
    name = "Custom LRC lyrics",
    description = "Replaces Spotify's lyrics with local .lrc files from " +
        "Android/data/com.spotify.music/files/lyrics. Put a file named " +
        "<Spotify track ID>.lrc or 'Artist - Title.lrc' for local files in that folder, " +
        "or map tracks to file names in index.txt. " +
        "Supports synced LRC, enhanced word timing and plain text lyrics.",
    default = true,
) {
    compatibleWith(SPOTIFY)
    extendWith("extensions/extension.mpe")

    execute {
        // Keep the application context so the extension can find its external files folder.
        val application = mutableClassDefBy("Lp/uqg1;")
        val applicationOnCreate = application.methods.singleOrNull {
            it.name == "onCreate" && it.parameterTypes.isEmpty() && it.returnType == "V"
        } ?: throw PatchException("Spotify application onCreate() not found")

        applicationOnCreate.addInstructions(
            0,
            """
                invoke-static {p0}, $HOOK->initialize(Landroid/content/Context;)V
            """.trimIndent(),
        )

        // The Now Playing lyrics card asks this class for lyrics. Hooking it covers both
        // the normal and the offline/cached code paths.
        val lyricsViewModel = mutableClassDefBy("Lp/u3j0;")
        val fetchLyrics = lyricsViewModel.methods.singleOrNull {
            it.name == "b" &&
                it.parameterTypes == listOf(
                    "Ljava/lang/String;",
                    "Ljava/lang/String;",
                    "Lp/yvi0;",
                    "Ljava/lang/String;",
                ) &&
                it.returnType == "Lio/reactivex/rxjava3/core/Single;"
        } ?: throw PatchException("Spotify lyrics view model fetch method not found")

        fetchLyrics.injectLyricsHook()

        // Spotify normally only offers lyrics when the track metadata advertises
        // has_lyrics. Local files don't have that metadata, so let the lyrics UI
        // proceed whenever our extension finds a matching custom file.
        val lyricsAvailability = mutableClassDefBy("Lp/rvi0;")
        val hasLyricsCheck = lyricsAvailability.methods.singleOrNull {
            it.name == "a" &&
                it.parameterTypes == listOf("Lcom/spotify/player/model/ContextTrack;") &&
                it.returnType == "Z"
        } ?: throw PatchException("Spotify lyrics availability check not found")

        val originalAvailabilityCheck = hasLyricsCheck.getInstruction(0)
        hasLyricsCheck.addInstructionsWithLabels(
            0,
            """
                invoke-virtual {p1}, Lcom/spotify/player/model/ContextTrack;->uri()Ljava/lang/String;
                move-result-object v0
                invoke-static {v0}, $HOOK->hasLyrics(Ljava/lang/String;)Z
                move-result v0
                if-eqz v0, :spotify_native
                const/4 v0, 0x1
                return v0
            """.trimIndent(),
            ExternalLabel("spotify_native", originalAvailabilityCheck),
        )

        // Local files have no track ID, so Spotify's lyrics card provider never
        // receives a cached lyrics element and the card is left out of the Now
        // Playing scroll list. Supply the element from the extension instead.
        val lyricsCardProvider = mutableClassDefBy("Lp/h3j0;")
        val provideLyricsCard = lyricsCardProvider.methods.singleOrNull {
            it.name == "d" &&
                it.parameterTypes == listOf(
                    "Lcom/spotify/player/model/ContextTrack;",
                    "Ljava/lang/String;",
                ) &&
                it.returnType == "Lio/reactivex/rxjava3/core/Maybe;"
        } ?: throw PatchException("Spotify lyrics card provider not found")

        val originalCardProvider = provideLyricsCard.getInstruction(0)
        provideLyricsCard.addInstructionsWithLabels(
            0,
            """
                invoke-static {p1, p2}, $HOOK->lyricsCardElement(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;
                move-result-object v0
                if-eqz v0, :spotify_native
                check-cast v0, Lio/reactivex/rxjava3/core/Maybe;
                return-object v0
            """.trimIndent(),
            ExternalLabel("spotify_native", originalCardProvider),
        )

        // Spotify's scroll card loader skips every spotify:local: track and returns an
        // empty card list. Let the extension supply the lyrics card for local tracks.
        val scrollLoader = mutableClassDefBy("Lp/cl40;")
        val scrollLoaderApply = scrollLoader.methods.singleOrNull {
            it.name == "apply" &&
                it.parameterTypes == listOf("Ljava/lang/Object;") &&
                it.returnType == "Ljava/lang/Object;"
        } ?: throw PatchException("Spotify scroll loader apply method not found")

        val originalScrollLoader = scrollLoaderApply.getInstruction(0)
        scrollLoaderApply.addInstructionsWithLabels(
            0,
            """
                invoke-static {p1}, $HOOK->scrollResultFor(Ljava/lang/Object;)Ljava/lang/Object;
                move-result-object v0
                if-eqz v0, :spotify_native
                check-cast v0, Lio/reactivex/rxjava3/core/Single;
                return-object v0
            """.trimIndent(),
            ExternalLabel("spotify_native", originalScrollLoader),
        )

        // Safety net for other callers: both the v2 and v3 lyrics repositories.
        for (repositoryClass in listOf("Lp/b4j0;", "Lp/iaj0;")) {
            val repository = mutableClassDefBy(repositoryClass)

            repository.methods.singleOrNull {
                it.name == "a" &&
                    it.parameterTypes == listOf("Ljava/lang/String;") &&
                    it.returnType == "Lio/reactivex/rxjava3/core/Single;"
            }?.injectLyricsHook()

            repository.methods.singleOrNull {
                it.name == "b" &&
                    it.parameterTypes == listOf("Ljava/lang/String;", "Ljava/lang/String;") &&
                    it.returnType == "Lio/reactivex/rxjava3/core/Single;"
            }?.injectLyricsHook()
        }
    }
}
