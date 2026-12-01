package crow.bench.e1

import crow.lens.Input
import crow.lens.LensGlass
import crow.lens.ListGroup
import crow.lens.ListTextField
import crow.lens.OtpInput
import crow.lens.SearchField
import crow.lens.TextArea
import crow.lens.ToolbarButton
import crow.runtime.PasswordTransformation
import crow.runtime.TextState
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.Lock
import crow.symbols.rounded.Mail
import crow.symbols.rounded.Settings
import crow.symbols.rounded.Visibility
import crow.symbols.rounded.VisibilityOff
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.GlassGroup
import crow.ui.Icon
import crow.ui.ImeAction
import crow.ui.KeyboardOptions
import crow.ui.KeyboardType
import crow.ui.LinearGradient
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.background
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.padding

/**
 * Lens fields gallery section: glass [SearchField] (standalone and `expandFrom` morphing),
 * shadcn-style [Input] and [TextArea], iOS [ListTextField] inside [ListGroup], and [OtpInput].
 */
@Ui
fun LensFieldsSection() {
    val searchQuery = signal("")
    val morphQuery = signal("")
    val email = signal("")
    val password = signal("")
    var showPassword by signal(false)
    val disabledState = TextState("Read-only value")
    val notes = signal("Tap to type multiple lines.\nGrows up to 4 lines, then scrolls.")
    val firstName = signal("Ada")
    val lastName = signal("Lovelace")
    val otp = signal("482")

    // Glass search fields over a vivid backdrop so the capsule and morphing button refract.
    Box(
        Modifier.fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .background(
                LinearGradient(listOf(0xFF0A84FF.toInt(), 0xFF5E5CE6.toInt(), 0xFF30B0C7.toInt())),
                RoundedCornerShape(28.dp),
            )
            .padding(16.dp)
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SearchField(
                value = searchQuery,
                placeholder = "Search Lens",
            )
            GlassGroup(Modifier.fillMaxWidth(), style = LensGlass.Chrome, spacing = 12.dp) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ToolbarButton(onClick = {}) { Icon(Symbols.Rounded.Settings, size = 20.dp) }
                    SearchField(
                        value = morphQuery,
                        placeholder = "Tap to expand",
                        expandFrom = "gallery-search",
                    )
                }
            }
        }
    }

    ListGroup(
        header = "Fields",
        footer = "1 dp border, 3 dp focus ring, live error state, and growing multi-line TextArea.",
    ) {
        Column(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Input(
                value = email,
                placeholder = "you@example.com",
                error =
                    if (email.value.isNotEmpty() && !email.value.contains("@"))
                        "Enter a valid email address"
                    else null,
                leading = { Icon(Symbols.Rounded.Mail, size = 18.dp) },
                keyboardOptions =
                    KeyboardOptions(type = KeyboardType.Email, imeAction = ImeAction.Next),
            )
            if (showPassword) {
                Input(
                    value = password,
                    placeholder = "Password",
                    leading = { Icon(Symbols.Rounded.Lock, size = 18.dp) },
                    trailing = {
                        Box(Modifier.clickable { showPassword = false }) {
                            Icon(Symbols.Rounded.VisibilityOff, size = 18.dp)
                        }
                    },
                    keyboardOptions =
                        KeyboardOptions(type = KeyboardType.Password, imeAction = ImeAction.Done),
                )
            } else {
                Input(
                    value = password,
                    placeholder = "Password",
                    leading = { Icon(Symbols.Rounded.Lock, size = 18.dp) },
                    trailing = {
                        Box(Modifier.clickable { showPassword = true }) {
                            Icon(Symbols.Rounded.Visibility, size = 18.dp)
                        }
                    },
                    keyboardOptions =
                        KeyboardOptions(type = KeyboardType.Password, imeAction = ImeAction.Done),
                    outputTransformation = PasswordTransformation,
                )
            }
            Input(
                state = disabledState,
                enabled = false,
            )
            TextArea(
                value = notes,
                placeholder = "Write a note…",
                minLines = 2,
                maxLines = 4,
            )
        }
    }

    ListGroup(
        header = "Grouped Form",
        footer = "Borderless iOS-style rows aligned by a label column.",
    ) {
        ListTextField(
            label = "First",
            value = firstName,
            placeholder = "Required",
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
        )
        ListTextField(
            label = "Last",
            value = lastName,
            placeholder = "Required",
            divider = false,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        )
    }

    ListGroup(
        header = "One-Time Code",
        footer = "One hidden field drives all six slots; paste fills all at once.",
    ) {
        Box(
            Modifier.fillMaxWidth().padding(16.dp),
            contentAlignment = Alignment.Center,
        ) {
            OtpInput(
                length = 6,
                value = otp,
                separatorAfter = 3,
            )
        }
    }
}
