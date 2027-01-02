package app.lianxu.independent

import androidx.compose.runtime.Composable

/** Thin compatibility wrapper delegating to the unified 3-container PluginUiContainer. */
@Composable
internal fun PluginChatSheet(
    plugin: InstalledPlugin,
    rootDir: java.io.File,
    vault: PluginVault?,
    registry: PluginRegistry,
    roleId: String?,
    onDismiss: () -> Unit,
    onProposeDraft: (String) -> Unit,
    store: Store? = null,
    roleName: String = "",
    initialParams: Map<String, Any?> = emptyMap(),
) {
    if (store != null) {
        PluginUiContainer(
            plugin = plugin,
            store = store,
            rootDir = rootDir,
            vault = vault,
            registry = registry,
            roleId = roleId,
            roleName = roleName,
            initialParams = initialParams,
            onDismiss = onDismiss,
            onProposeDraft = onProposeDraft,
        )
    }
}
