package com.clauderemote.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.clauderemote.model.ClaudeAccount
import com.clauderemote.model.accountSlugFromEmail
import com.clauderemote.ui.components.FloatingDialog
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRThemeSnapshot
import com.clauderemote.ui.theme.CRType

/**
 * Prompt for a label identifying a new Claude login. The real email isn't
 * known until the OAuth flow completes, so this only picks the slug the
 * account will live under on the server (`~/.claude-remote/accounts/<slug>/`)
 * — see [ClaudeAccount].
 */
@Composable
fun AddAccountDialog(
    existingSlugs: Set<String>,
    onDismiss: () -> Unit,
    onConfirm: (label: String) -> Unit,
) {
    val c = CRTheme.colors
    var label by remember { mutableStateOf("") }
    val slug = remember(label) { accountSlugFromEmail(label) }
    val collision = label.isNotBlank() && slug in existingSlugs

    FloatingDialog(
        visible = true,
        onDismiss = onDismiss,
        theme = CRThemeSnapshot.current(),
        title = { Text("Add account", color = c.text) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "A short name for this login — you'll sign in with the real Claude account next.",
                    style = CRType.bodyDim, color = c.textDim,
                )
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    label = { Text("Name") },
                    placeholder = { Text("e.g. work, personal") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (label.isNotBlank()) {
                    Text("Slug: $slug", style = CRType.monoTiny, color = c.textDim)
                }
                if (collision) {
                    Text("An account with that name already exists.", style = CRType.bodyDim, color = c.disconnected)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = label.isNotBlank() && !collision,
                onClick = { onConfirm(label.trim()) },
            ) { Text("Continue", color = c.accent) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = c.textDim) }
        },
    )
}

/**
 * OAuth sign-in card for a freshly provisioned account — the same de-wrapped
 * URL + paste-code pattern as the in-session `/login` card in TerminalScreen
 * (Claude prints the URL hard-wrapped across terminal rows, which breaks a
 * naive copy from the raw terminal).
 */
/**
 * Shown between "add account" and the OAuth URL appearing. The pane takes a
 * moment to render it, and a login that never starts has to surface as an error
 * rather than a spinner that never resolves — otherwise the user is left with a
 * provisioned account dir and no way to tell it failed.
 */
@Composable
fun AccountLoginPendingDialog(
    timedOut: Boolean,
    onCancel: () -> Unit,
    /** The account was just created by this sign-in; false = an existing one is being renewed. */
    isNew: Boolean = true,
    onRetry: (() -> Unit)? = null,
) {
    val c = CRTheme.colors
    var asking by remember { mutableStateOf(false) }
    if (asking && !timedOut) {
        CancelSignInDialog(onKeep = { asking = false }, onCancel = onCancel)
        return
    }
    FloatingDialog(
        visible = true,
        onDismiss = { if (timedOut) onCancel() else asking = true },
        theme = CRThemeSnapshot.current(),
        title = { Text(if (timedOut) "Sign-in didn't start" else "Starting sign-in…", color = c.text) },
        text = {
            if (timedOut) {
                Text(
                    if (isNew) "No sign-in page appeared on the server. The account folder may have been " +
                        "created without a login — try again, or remove it."
                    else "No sign-in page appeared on the server. The account was not changed.",
                    style = CRType.bodyDim,
                    color = c.textDim,
                )
            } else {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    CircularProgressIndicator(modifier = Modifier.width(20.dp), color = c.text)
                    Text("Waiting for the sign-in page…", style = CRType.bodyDim, color = c.textDim)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onCancel) {
                Text(if (timedOut) "OK" else "Cancel", color = c.text)
            }
        },
        dismissButton = if (timedOut && onRetry != null) {
            { TextButton(onClick = onRetry) { Text("Retry", color = c.accent) } }
        } else null,
    )
}

/** A tap beside a sign-in dialog (or Back) asks first: cancelling ends the login on the server and its code with it. */
@Composable
private fun CancelSignInDialog(onKeep: () -> Unit, onCancel: () -> Unit) {
    val c = CRTheme.colors
    FloatingDialog(
        visible = true,
        onDismiss = onKeep,
        theme = CRThemeSnapshot.current(),
        title = { Text("Cancel sign-in?", color = c.text) },
        text = { Text("A code from the browser will stop working.", style = CRType.bodyDim, color = c.textDim) },
        confirmButton = { TextButton(onClick = onKeep) { Text("Keep waiting", color = c.accent) } },
        dismissButton = { TextButton(onClick = onCancel) { Text("Cancel sign-in", color = c.disconnected) } },
    )
}

@Composable
fun AccountLoginDialog(
    url: String,
    onOpenUrl: () -> Unit,
    onSubmitCode: (String) -> Unit,
    onCancel: () -> Unit,
    /** A code is on its way or being confirmed. */
    busy: Boolean = false,
    error: String? = null,
) {
    val c = CRTheme.colors
    val clipboard = LocalClipboardManager.current
    var code by remember(url) { mutableStateOf("") }
    var asking by remember { mutableStateOf(false) }
    if (asking) {
        CancelSignInDialog(onKeep = { asking = false }, onCancel = onCancel)
        return
    }

    FloatingDialog(
        visible = true,
        onDismiss = { asking = true },
        theme = CRThemeSnapshot.current(),
        title = { Text("Sign in", color = c.text) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = onOpenUrl, contentPadding = PaddingValues(horizontal = 0.dp)) {
                        Text("Open sign-in page", color = c.accent)
                    }
                    TextButton(onClick = { clipboard.setText(AnnotatedString(url)) }) {
                        Text("Copy URL", color = c.accent)
                    }
                }
                OutlinedTextField(
                    value = code,
                    onValueChange = { code = it },
                    label = { Text("Code") },
                    singleLine = true,
                    keyboardOptions = plainKeyboard(androidx.compose.ui.text.input.KeyboardType.Ascii),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    if (busy) "Checking the sign-in…" else "Sign in in the browser, then paste the code Claude gives you.",
                    style = CRType.bodyDim, color = c.textDim,
                )
                if (error != null) Text(error, style = CRType.bodyDim, color = c.disconnected)
            }
        },
        confirmButton = {
            val can = code.isNotBlank() && !busy
            TextButton(enabled = can, onClick = { onSubmitCode(code.trim()) }) {
                Text("Submit", color = if (can) c.accent else c.textDim)
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) { Text("Cancel", color = c.textDim) }
        },
    )
}

/** Confirms deleting a non-default account's isolated server-side config dir + credentials. */
@Composable
fun RemoveAccountConfirmDialog(
    account: ClaudeAccount,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    serverName: String? = null,
) {
    val c = CRTheme.colors
    FloatingDialog(
        visible = true,
        onDismiss = onDismiss,
        theme = CRThemeSnapshot.current(),
        title = { Text("Remove account", color = c.text) },
        text = {
            Text(
                "Remove \"${account.label}\"? Its saved credentials and isolated config on " +
                    "${serverName ?: "the server"} will be deleted. This does not affect the Claude account itself — only " +
                    "this app's ability to use it.",
                color = c.textDim,
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text("Remove", color = c.disconnected) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = c.textDim) }
        },
    )
}

/**
 * Switch the account a LIVE session runs Claude under. Claude restarts to
 * pick up the new `CLAUDE_CONFIG_DIR`, but — unlike closing a session — the
 * SAME conversation resumes right after, so the copy says that explicitly
 * rather than let the user assume they'd lose it.
 */
@Composable
fun SwitchAccountDialog(
    accounts: List<ClaudeAccount>,
    currentSlug: String?,
    /**
     * This folder's policy. Nothing is hidden on its basis — a non-preferred pick
     * is offered and merely warned about, so the guard prevents a mis-tap without
     * locking the owner out of their own folder.
     */
    folderPolicy: com.clauderemote.model.FolderPolicy? = null,
    onDismiss: () -> Unit,
    onConfirm: (accountSlug: String?) -> Unit,
    /** Each login's limits under its name; null = not shown. */
    usage: AccountUsageSource? = null,
) {
    val c = CRTheme.colors
    val reads = rememberUsageReads(accounts, usage)
    var selected by remember { mutableStateOf(currentSlug) }
    val offPolicy = !com.clauderemote.model.isAccountPreferred(folderPolicy, selected)

    FloatingDialog(
        visible = true,
        onDismiss = onDismiss,
        theme = CRThemeSnapshot.current(),
        title = { Text("Switch account", color = c.text) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "Claude restarts in this session to switch accounts — the conversation " +
                        "itself is preserved and resumes right after. The new account gets a copy of its " +
                        "history, which that account's organization may be able to read.",
                    style = CRType.bodyDim, color = c.textDim,
                )
                if (offPolicy) {
                    Text(
                        "This folder isn't set up for that account. Switching anyway is fine — " +
                            "this is a reminder, not a restriction.",
                        style = CRType.bodyDim,
                        color = c.disconnected,
                    )
                }
                Spacer(Modifier.height(4.dp))
                accounts.forEach { acc ->
                    // Normalize the default account to the same null the rest of the
                    // account-slug plumbing uses for "no override" — see ClaudeAccount.kt.
                    val slug = if (acc.isDefault) null else acc.slug
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { selected = slug },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        RadioButton(
                            selected = selected == slug,
                            onClick = { selected = slug },
                            colors = RadioButtonDefaults.colors(selectedColor = c.accent, unselectedColor = c.textDim),
                        )
                        Column(Modifier.weight(1f)) {
                            Text(acc.label, style = CRType.cardTitle, color = c.text)
                            if (acc.subtitle.isNotBlank()) {
                                Text(acc.subtitle, style = CRType.bodyDim, color = c.textDim)
                            }
                            if (!com.clauderemote.model.isAccountPreferred(folderPolicy, slug)) {
                                Text(
                                    "not set up for this folder",
                                    style = CRType.monoTiny,
                                    color = c.disconnected,
                                )
                            }
                            if (usage != null) AccountSwitchUsage(usage.of(slug), reads[slug])
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = selected != currentSlug,
                onClick = { onConfirm(selected) },
            ) {
                // The label itself carries the warning, so a mis-tap can't sail
                // through unnoticed without adding a second nested dialog.
                Text(
                    if (offPolicy) "Switch anyway" else "Switch",
                    color = if (offPolicy) c.disconnected else c.accent,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = c.textDim) }
        },
    )
}
