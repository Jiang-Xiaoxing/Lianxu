package app.lianxu.independent

internal data class PurposeOptions(val visible: List<ModelConfig>)

/** Presentation only: keep the catalog's capability policy and the current selection. */
internal fun purposeOptions(configs: List<ModelConfig>, purpose: ModelPurpose, current: String) =
    PurposeOptions(ProviderCatalog.configurations(configs, purpose, current).distinctBy { it.id })
