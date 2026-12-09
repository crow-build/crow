# Crow Material 3 (`crow-material3`) Reference

Package: `crow.material3` (`:crow-material3`). Optional design system built over `:crow-ui`'s public API.

## Theme, Live 48-Role ColorScheme & Ripple

```kotlin
val scheme = rememberSystemColorScheme(
    light = { dynamicLightColorScheme(appContext()) }, // API 34+ semantic, 31-33 Monet, <31 baseline
    dark = { dynamicDarkColorScheme(appContext()) },
)
// Or switch palettes in place with ZERO remounts:
// scheme.applyFrom(if (dark) darkColorScheme() else lightColorScheme())

MaterialTheme(
    colorScheme = scheme, // live! updates via applyFrom in place
    typography = Typography(), // 15 signal-backed M3 roles (display/headline/title/body/label × Large/Medium/Small)
    shapes = Shapes(), // @Once: extraSmall=4.dp, small=8.dp, medium=12.dp, large=16.dp, extraLarge=28.dp, full=1000.dp
    motionScheme = MotionScheme.Bouncy, // @Once
) {
    // Access tokens anywhere via MaterialTheme.colorScheme, MaterialTheme.typography, MaterialTheme.shapes
}
```
- **48 signal-backed `ColorScheme` roles:** `primary`, `onPrimary`, `primaryContainer`, `onPrimaryContainer`, `inversePrimary`, `secondary*`, `tertiary*`, `background`, `onBackground`, `surface`, `onSurface`, `surfaceVariant`, `onSurfaceVariant`, `surfaceTint`, `inverseSurface`, `inverseOnSurface`, `error*`, `outline`, `outlineVariant`, `scrim`, `surfaceBright`, `surfaceDim`, `surfaceContainer{Lowest,Low,,High,Highest}`, `{primary,secondary,tertiary}Fixed{,Dim}`, `on{Primary,Secondary,Tertiary}Fixed{,Variant}`.
- **Helpers:** `color.withAlpha(alpha)` (`crow.color`), `scheme.contentColorFor(bg)`, `scheme.surfaceColorAtElevation(dp)`.
- **`MaterialTheme` ambient defaults:** `LocalIndication(ripple())`, `LocalContentColor(onSurface)`, `LocalTextSelectionColors(primary / 40%)`, `LocalTextStyle(initial bodyLarge)`, `LocalMotionScheme`.
- **`ripple(bounded = true, radius = Dp.Unspecified, color = Unspecified): Indication`** (respects `Motion.timeScale <= 0f`).

## Complete Component Catalog (`crow.material3`)

Customize any component cleanly by composing its `Defaults` style with `+ style { ... }`.

| Category | Components & Defaults |
|---|---|
| **Surface & Dividers** | `Surface` (tonal elevation + content color cascade), `HorizontalDivider` (`DividerDefaults`) |
| **Buttons** | `Button`, `FilledTonalButton`, `OutlinedButton`, `TextButton` (`ButtonDefaults.{Filled,FilledTonal,Outlined,Text}`) |
| **FABs** | `FloatingActionButton`, `SmallFloatingActionButton`, `LargeFloatingActionButton`, `ExtendedFloatingActionButton` (`FloatingActionButtonDefaults`, `expandedByScroll()`) |
| **Icon Buttons** | `IconButton`, `FilledIconButton`, `FilledTonalIconButton`, `OutlinedIconButton`, `IconToggleButton`, `FilledIconToggleButton`, `FilledTonalIconToggleButton`, `OutlinedIconToggleButton` (`IconButtonDefaults`) |
| **Segmented & Chips** | `SingleChoiceSegmentedButtonRow`, `MultiChoiceSegmentedButtonRow`, `SegmentedButton` (`SegmentedButtonDefaults`); `AssistChip`, `FilterChip`, `InputChip` (`ChipDefaults`) |
| **Selection & Sliders** | `Switch` (`SwitchDefaults`), `Checkbox` (`CheckboxDefaults`), `RadioButton` (`RadioButtonDefaults`), `Slider` (`SliderDefaults`, `SliderColors`) |
| **Text Fields** | `TextField`, `OutlinedTextField` (both `TextState` and `Signal<String>` overloads; floating label notch, prefix, suffix, error, password; `TextFieldDefaults`) |
| **Cards & Lists** | `Card`, `ElevatedCard`, `OutlinedCard` (static & clickable overloads; `CardDefaults`), `ListItem` (`ListItemDefaults`) |
| **Progress, Badges & Refresh** | `CircularProgressIndicator`, `LinearProgressIndicator` (indeterminate & determinate `() -> Float`; `ProgressIndicatorDefaults`), `Badge`, `BadgedBox` (`BadgeDefaults`), `PullToRefreshBox`, `PullToRefreshState` (`PullToRefreshDefaults`) |
| **App Bars & Tabs** | `TopAppBar`, `CenterAlignedTopAppBar`, `MediumTopAppBar`, `LargeTopAppBar` (`TopAppBarDefaults`); `PrimaryTabRow`, `SecondaryTabRow`, `ScrollableTabRow`, `Tab` (`TabRowDefaults`) |
| **Scaffold & Adaptive Nav** | `Scaffold` (`ScaffoldDefaults`), `NavigationBar`/`NavigationBarItem`, `NavigationRail`/`NavigationRailItem`, `ModalNavigationDrawer`/`PermanentNavigationDrawer`/`ModalDrawerSheet`/`PermanentDrawerSheet`/`NavigationDrawerItem`/`rememberDrawerState`, `NavigationSuiteScaffold` (`NavigationSuiteType`, `WindowWidthSizeClass.{Compact,Medium,Expanded}`) |
| **Dialogs, Sheets & Menus** | `AlertDialog`, `BasicAlertDialog` (`AlertDialogDefaults`), `ModalBottomSheet`, `rememberModalBottomSheetState` (`BottomSheetDefaults`), `DropdownMenu`, `DropdownMenuItem` (`MenuDefaults`, `MenuItemColors`) |
| **Tooltips & Feedback** | `PlainTooltip`, `RichTooltip`, `richTooltipState` (`TooltipDefaults`), `Snackbar`, `SnackbarHost`, `SnackbarHostState` (`SnackbarDefaults`), `NotificationBanner`, `NotificationBannerHost`, `NotificationBannerHostState` (`NotificationBannerDefaults`) |

## Practical Tips
- **Progress track contrast on filled `Card`:** Default progress `trackColor` (`secondaryContainer`) can be close to filled `Card` (`surfaceContainerHighest`) in violet palettes — pair progress indicators with `ElevatedCard` or pass an explicit `trackColor`.
- **Adaptive navigation:** `NavigationSuiteScaffold` automatically switches `NavigationBar` (`Compact`) → `NavigationRail` (`Medium`) → permanent `NavigationDrawer` (`Expanded`) using reactive `windowSize()` signals with zero manual breakpoint listeners.
- **Keyboard roving focus & typeahead:** `PrimaryTabRow`/`SecondaryTabRow`/`ScrollableTabRow` (`Tab`), `SingleChoiceSegmentedButtonRow` (`SegmentedButton`), and `RadioButton` inside `crow.ui.RadioGroup` collapse to one Tab stop with automatic selection-follows-focus and typeahead; `MultiChoiceSegmentedButtonRow`, `NavigationBar`, `NavigationRail`, and `DropdownMenu` move focus with arrows/typeahead without auto-activating (`Enter`/`Space` activates; keyboard-opened `DropdownMenu` focuses its first enabled item and restores trigger focus on Escape).
