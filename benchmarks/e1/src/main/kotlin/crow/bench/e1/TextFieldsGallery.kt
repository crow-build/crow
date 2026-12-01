package crow.bench.e1

import crow.material3.MaterialTheme
import crow.material3.OutlinedTextField
import crow.material3.Surface
import crow.material3.Switch
import crow.material3.TextField
import crow.material3.darkColorScheme
import crow.material3.lightColorScheme
import crow.runtime.PasswordTransformation
import crow.runtime.TextState
import crow.runtime.Ui
import crow.signals.derived
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Capitalization
import crow.ui.Column
import crow.ui.ImeAction
import crow.ui.KeyboardOptions
import crow.ui.KeyboardType
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Text
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.padding

/**
 * Gallery section for Material 3 text fields ([TextField] and [OutlinedTextField]), demonstrating
 * floating labels (layer-phase animation), placeholders, leading and trailing icons, prefix and
 * suffix, live error validation, password masking ([PasswordTransformation]), disabled fields, and
 * in-place light/dark theme switching over a tonal surface.
 */
@Ui
internal fun TextFieldsGallery() {
    val scheme = lightColorScheme()
    var dark by signal(false)

    val name = signal("")
    val amount = signal("42")
    val email = signal("ada@")
    val password = TextState("secret")
    val locked = signal("Read-only")

    MaterialTheme(colorScheme = scheme) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            tonalElevation = 1.dp,
            shadowElevation = 1.dp,
        ) {
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Dark theme", style = MaterialTheme.typography.titleMedium)
                    Switch(
                        checked = dark,
                        onCheckedChange = { next ->
                            dark = next
                            scheme.applyFrom(if (next) darkColorScheme() else lightColorScheme())
                        },
                    )
                }

                // 1. Filled TextField (empty initially: resting label -> floats on focus/type).
                Box(Modifier.padding(top = 12.dp)) {
                    TextField(
                        value = name,
                        label = { Text("Name") },
                        placeholder = { Text("Ada Lovelace") },
                        leadingIcon = { Text("@") },
                        supportingText = { Text("Filled field with floating label") },
                        keyboardOptions =
                            KeyboardOptions(
                                capitalization = Capitalization.Words,
                                imeAction = ImeAction.Next,
                            ),
                    )
                }

                // 2. Filled TextField with prefix and suffix (pre-filled: label starts floated).
                Box(Modifier.padding(top = 12.dp)) {
                    TextField(
                        value = amount,
                        label = { Text("Amount") },
                        prefix = { Text("\$") },
                        suffix = { Text("USD") },
                        keyboardOptions =
                            KeyboardOptions(
                                type = KeyboardType.Decimal,
                                imeAction = ImeAction.Next,
                            ),
                    )
                }

                // 3. OutlinedTextField with live error state (starts invalid "ada@"; adding "."
                // clears error).
                val emailError by derived { email.value.isNotEmpty() && !email.value.contains(".") }
                Box(Modifier.padding(top = 12.dp)) {
                    OutlinedTextField(
                        value = email,
                        label = { Text("Email") },
                        placeholder = { Text("you@example.com") },
                        trailingIcon = { Text(if (emailError) "!" else "✓") },
                        supportingText = {
                            Text(if (emailError) "Include a domain (e.g. .com)" else "Looks good")
                        },
                        isError = emailError,
                        keyboardOptions =
                            KeyboardOptions(
                                type = KeyboardType.Email,
                                imeAction = ImeAction.Next,
                            ),
                    )
                }

                // 4. OutlinedTextField with PasswordTransformation.
                Box(Modifier.padding(top = 12.dp)) {
                    OutlinedTextField(
                        state = password,
                        label = { Text("Password") },
                        placeholder = { Text("At least 6 characters") },
                        supportingText = { Text("Masked with PasswordTransformation") },
                        outputTransformation = PasswordTransformation,
                        keyboardOptions =
                            KeyboardOptions(
                                type = KeyboardType.Password,
                                autoCorrect = false,
                                imeAction = ImeAction.Done,
                            ),
                    )
                }

                // 5. Disabled Filled TextField.
                Box(Modifier.padding(top = 12.dp)) {
                    TextField(
                        value = locked,
                        enabled = false,
                        label = { Text("Disabled") },
                        supportingText = { Text("Non-interactive disabled field") },
                    )
                }
            }
        }
    }
}
