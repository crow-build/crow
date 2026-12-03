package crow.ui.node

import crow.ui.SemanticWindowWatchers

internal fun isAccessibilityActive(): Boolean =
    NodeAccessibilityProvider.anyActive || SemanticWindowWatchers.anyActive
