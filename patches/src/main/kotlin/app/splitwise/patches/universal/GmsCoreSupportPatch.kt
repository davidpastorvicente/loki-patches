/*
 * Copyright (C) 2026 Lokesh Sparrow
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package app.splitwise.patches.universal

import app.loki.patches.universal.appGmsCoreSupportPatch
import app.splitwise.patches.shared.Constants.COMPATIBILITY_SPLITWISE

@Suppress("unused")
val gmsCoreSupportPatch = appGmsCoreSupportPatch(
    name = "MicroG support (Splitwise)",
    description = "Google sign-in, Drive and notifications work through MicroG instead of Google Play " +
        "services. MicroG must be installed and signed in.",
    compatibility = COMPATIBILITY_SPLITWISE,
)
