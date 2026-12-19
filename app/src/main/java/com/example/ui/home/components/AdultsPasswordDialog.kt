package com.example.ui.home.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.home.AdultsPasswordError

/**
 * 1.0.21: the adults-section password dialog — ENTER-only. The password
 * is one fixed password for everyone (AdultPasswordStore); there is no
 * create/repeat flow and no forgot/clear flow any more. Under the field
 * sits "رمز رو بلد نیستم", which sends the user to the maker on
 * Telegram. A wrong password keeps the dialog open with the error
 * shown; the lists stay hidden (the ViewModel only loads them on
 * success).
 */
@Composable
fun AdultsPasswordDialog(
  error: AdultsPasswordError?,
  onConfirm: (String) -> Unit,
  onDismiss: () -> Unit,
  onDontKnowPassword: () -> Unit,
) {
  // 1.0.22: rememberSaveable, not remember — MainActivity recreates
  // on rotation, and the typed password must survive it like the
  // dialog itself (whose visibility lives in the ViewModel) does.
  var password by rememberSaveable { mutableStateOf("") }
  AlertDialog(
    onDismissRequest = onDismiss,
    title = {
      Text(text = stringResource(R.string.adults_password_title_enter))
    },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(
          value = password,
          onValueChange = { password = it },
          label = { Text(text = stringResource(R.string.adults_password_hint)) },
          singleLine = true,
          visualTransformation = PasswordVisualTransformation(),
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
          modifier = Modifier.fillMaxWidth().testTag("adults_password_field"),
        )
        if (error != null) {
          Text(
            text =
              stringResource(
                when (error) {
                  AdultsPasswordError.WRONG -> R.string.adults_password_wrong
                  AdultsPasswordError.SUBSCRIPTION_INVALID ->
                    R.string.adults_password_subscription_invalid
                  AdultsPasswordError.UNREACHABLE -> R.string.adults_password_unreachable
                  AdultsPasswordError.TOO_MANY_ATTEMPTS ->
                    R.string.adults_password_too_many_attempts
                },
              ),
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodyMedium,
          )
        }
        TextButton(
          onClick = onDontKnowPassword,
          modifier = Modifier.testTag("adults_password_dont_know"),
        ) {
          Text(text = stringResource(R.string.adults_password_dont_know))
        }
      }
    },
    confirmButton = {
      TextButton(
        onClick = { onConfirm(password) },
        modifier = Modifier.testTag("adults_password_confirm"),
      ) {
        Text(text = stringResource(R.string.adults_password_confirm))
      }
    },
    dismissButton = {
      TextButton(
        onClick = onDismiss,
        modifier = Modifier.testTag("adults_password_cancel"),
      ) {
        Text(text = stringResource(R.string.action_cancel))
      }
    },
  )
}
