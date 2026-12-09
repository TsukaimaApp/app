package app.tsukaima.domain.assist

/**
 * The model that answers in the device-assistant sheet (Settings → Voice → Assistant model). A pick from Hermes'
 * list carries its [provider]; a name the user typed has none and goes to Hermes as typed.
 */
data class AssistModel(val model: String, val provider: String?)
