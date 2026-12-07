package com.oriva.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.oriva.design.ChoiceChips
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun LoginDialog(
    submitting: Boolean,
    isSelfHosted: Boolean,
    onDismiss: () -> Unit,
    sendCode: suspend (String) -> String?,
    error: String?,
    onSubmit: (String, String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var account by remember { mutableStateOf("") }
    var credential by remember { mutableStateOf("") }
    var useCode by remember(isSelfHosted) { mutableStateOf(false) }
    var showPassword by remember { mutableStateOf(false) }
    var cooldown by remember { mutableIntStateOf(0) }
    var sendMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(cooldown) {
        if (cooldown > 0) {
            delay(1_000)
            cooldown--
        }
    }

    FormDialog(
        title = "账号登录",
        onDismiss = onDismiss,
        valid = !submitting && account.isNotBlank() && credential.isNotBlank(),
        onConfirm = { onSubmit(account.trim(), credential, useCode && !isSelfHosted) },
        error = error,
        confirmLabel = if (submitting) "登录中…" else "确认",
        dismissEnabled = !submitting,
    ) {
        OutlinedTextField(account, { account = it }, label = { Text("手机号或邮箱") }, singleLine = true, enabled = !submitting)
        if (!isSelfHosted) {
            ChoiceChips(
                listOf(false to "密码登录", true to "验证码登录"),
                useCode,
                { useCode = it; credential = ""; sendMessage = null },
            )
        }
        val codeMode = useCode && !isSelfHosted
        OutlinedTextField(
            credential,
            { credential = it },
            label = { Text(if (codeMode) "验证码" else "密码") },
            singleLine = true,
            enabled = !submitting,
            visualTransformation = if (codeMode || showPassword) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = if (codeMode) KeyboardType.Number else KeyboardType.Password),
            trailingIcon = if (codeMode) {
                {
                    TextButton(
                        onClick = {
                            scope.launch {
                                val err = sendCode(account.trim())
                                sendMessage = err
                                if (err == null) cooldown = 60
                            }
                        },
                        enabled = !submitting && account.isNotBlank() && cooldown == 0,
                    ) { Text(if (cooldown > 0) "${cooldown}s" else "获取验证码") }
                }
            } else {
                {
                    IconButton(onClick = { showPassword = !showPassword }) {
                        Icon(
                            if (showPassword) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                            contentDescription = if (showPassword) "隐藏密码" else "显示密码",
                        )
                    }
                }
            },
        )
        sendMessage?.let {
            Text(it, color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
internal fun FormDialog(
    title: String,
    onDismiss: () -> Unit,
    valid: Boolean,
    onConfirm: () -> Unit,
    error: String? = null,
    confirmLabel: String = "确认",
    dismissEnabled: Boolean = true,
    fields: @Composable ColumnScope.() -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) { fields(); error?.let { Text(it, color = MaterialTheme.colorScheme.error) } } },
        confirmButton = { Button(modifier = Modifier.heightIn(min = 48.dp), onClick = onConfirm, enabled = valid) { Text(confirmLabel) } },
        dismissButton = { TextButton(onClick = onDismiss, enabled = dismissEnabled, modifier = Modifier.heightIn(min = 48.dp)) { Text("取消") } }
    )
}
