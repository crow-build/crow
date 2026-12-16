// One concrete case for each stage in the package's catalog flow.
export const walkthroughs: Record<string, string[]> = {
  query: [
    "Use the same item ID for the feed and the detail screen.",
    "When someone taps the heart, update that item in the cache.",
    "Refresh the item to reconcile the local change with the server.",
  ],
  state: [
    "An upload receives a cancellation event.",
    "The machine checks whether the file is still uploading.",
    "Return to idle. A late success has no transition from this state.",
  ],
  store: [
    "Encode the draft and its conversation ID as typed values.",
    "Write the draft and the last open ID together in one transaction.",
    "Reopen the app to find the draft in the correct conversation.",
  ],
  image: [
    "Two profile photos share a URL but request different sizes.",
    "Decode each requested size with the host’s image backend.",
    "The thumbnail and full-size photo keep distinct cache entries.",
  ],
  ui: [
    "Create a row with an avatar, a name and a role.",
    "The text labels read the current name and role.",
    "A longer name can change layout. A new avatar tint only needs a repaint.",
  ],
  runtime: [
    "A process owner opens the account’s shared connection.",
    "The Android host changes when the device rotates.",
    "A restored screen can subscribe to the same connection.",
  ],
  router: [
    "A notification opens /orders/42.",
    "The router matches the path and parses the order ID.",
    "Opening the order pushes a destination. Back returns to the list.",
  ],
  motion: [
    "A swipe releases the sheet with upward velocity.",
    "The spring heads toward the open position. Another drag can interrupt it.",
    "Read the position at each frame to place the sheet.",
  ],
  media: [
    "The player loads a podcast episode.",
    "Playback advances and publishes a new position.",
    "The scrubber moves and the remaining time updates.",
  ],
  system: [
    "The app registers a worker for inbox sync.",
    "Request a background sync when a network is available.",
    "Android can start the worker even when the inbox is closed.",
  ],
  guide: [
    "A writer finishes their first note.",
    "The guide checks whether the pinning tip has already appeared.",
    "Point the tip at the pin button once it is on screen.",
  ],
  material3: [
    "Generate light and dark colors for the app.",
    "Choose a scheme from the current theme.",
    "A button reads its container and foreground colors from the theme.",
  ],
  lens: [
    "A photo scrolls behind a toolbar.",
    "The Lens surface samples the backdrop and applies its glass treatment.",
    "The controls stay in the foreground while the photo moves.",
  ],
  symbols: [
    "Reference a typed icon in your toolbar.",
    "Collect only the glyphs the application uses.",
    "Display the selected symbol at the desired size and weight.",
  ],
  agent: [
    "Record a proposed message in the run log.",
    "Wait for approval before sending the message.",
    "After a restart, restore the pending decision from recorded events.",
  ],
  "agent-android": [
    "An agent asks to change a private document.",
    "The app requests a device confirmation for that action.",
    "The decision applies only to the reviewed request and arguments.",
  ],
  "agent-ui": [
    "A tool proposes sending a message.",
    "Show the recipient and body in your approval panel.",
    "Return the user’s decision to the suspended run.",
  ],
  "agent-bridge": [
    "Capture a debug screen’s semantic tree.",
    "Check whether the target accepts the requested action.",
    "Tap the allowed control and inspect the resulting screen.",
  ],
  markdown: [
    "A response arrives a few words at a time.",
    "Parse the growing document as the closing code fence arrives.",
    "Display the code block in the conversation.",
  ],
  genui: [
    "A response describes a card and includes a text explanation.",
    "Check the document version and its root against the supported format.",
    "Render a supported card or fall back to the text explanation.",
  ],
  "lens-agent": [
    "A response arrives with a series of events.",
    "Show the run’s available progress in a collapsible panel.",
    "Display the completed answer with Lens styling.",
  ],
  cli: [
    "Run crow new trails to create an Android project.",
    "From the project folder, run crow test.",
    "Run crow dev with a device connected to launch the app.",
  ],
  compiler: [
    "A price label reads a signal in Kotlin.",
    "The compiler identifies the read and its destination.",
    "When the price changes, its binding updates the label.",
  ],
  build: [
    "Read the app ID and SDK settings from crow.jsonc.",
    "Compile the app and package its resources.",
    "Install the resulting debug APK on your Android device.",
  ],
  live: [
    "Change the title of an open screen.",
    "A compatible change can ship as a small DEX update.",
    "See the new title while the current screen stays open.",
  ],
  "live-android": [
    "Launch the debug app on a device.",
    "Ask the running app for its UI tree.",
    "Read the current hierarchy before changing the screen.",
  ],
  codegen: [
    "Declare a page in the app’s routes directory.",
    "The generator discovers the page and its path.",
    "Compile the generated route definitions alongside the app.",
  ],
  "gradle-plugin": [
    "Declare SDK levels and app identity in crow.jsonc.",
    "The Crow app plugin configures the Android build from those settings.",
    "Build the release bundle with the Android Gradle Plugin.",
  ],
  bom: [
    "Import the Crow platform in the consuming module.",
    "The platform constrains the versions of its listed artifacts.",
    "Request Signals without repeating its version in the dependency.",
  ],
  "runtime-test": [
    "Create a process host in a JVM test.",
    "Start a subscription and then close its owner.",
    "Assert that cleanup ran when the host closed.",
  ],
  "ui-test": [
    "Mount a counter in the headless UI test host.",
    "Find the increment control by its label and tap it.",
    "Read the updated text and check that the count is one.",
  ],
};
