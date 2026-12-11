package app.tubehaus.sampling.store

import kotlinx.serialization.Serializable

/** Die Einstellungen des Sampling-Moduls, wie die des Browser-Plugins (Vault, Ordner, Vorlage, Sync). */
@Serializable
data class SamplingSettings(
    /** der Obsidian-Vault, in den exportiert wird; leer = Obsidian-Button bleibt ausgeblendet */
    val vault: String = "",
    /** der Zielordner im Vault, wie "Sampling-Inbox" im Plugin */
    val folder: String = "Sampling-Inbox",
    /** der Vault-Ordner auf der Festplatte (absoluter Pfad), damit der Export das Cover als PNG hineinschreiben kann; leer = ohne Cover */
    val vaultPath: String = "",
    /** Ordner für den WAV-Export (absoluter Pfad); leer = Plattform-Standard (Desktop: Musik\SampleHaus) */
    val wavPath: String = "",
    /** eigene Notizvorlage mit {title} {artist} {timestamp} {bpm} {key} {speed} {source} {tags} {notes} {url} {whosampled} {date}; leer = Standard */
    val template: String = "",
    /** Basisadresse der eigenen TubeHaus-Instanz fuer den Sync, z. B. https://tube.example.de */
    val serverUrl: String = "",
    /** Sync-Token aus den Server-Einstellungen */
    val token: String = "",
    /** Tonart-Schreibweise wie im Plugin: "both" = Am (8A), "name" = Am, "camelot" = 8A */
    val keyFormat: String = "both",
    /** Tempo-Erkennung bevorzugt wie im Plugin: "hiphop" ~90, "default" ~100, "dance" ~128 BPM */
    val bpmRange: String = "default",
)
