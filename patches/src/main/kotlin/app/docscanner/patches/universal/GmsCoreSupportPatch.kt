/*
 * Copyright (C) 2026 Lokesh Sparrow
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package app.docscanner.patches.universal

import app.loki.patches.universal.appGmsCoreSupportPatch
import app.docscanner.patches.shared.Constants.COMPATIBILITY_DOCSCANNER

@Suppress("unused")
val gmsCoreSupportPatch = appGmsCoreSupportPatch(
    name = "MicroG support (Doc Scanner)",
    description = "Google sign-in, Drive and notifications work through MicroG instead of Google Play " +
        "services. MicroG must be installed and signed in.",
    compatibility = COMPATIBILITY_DOCSCANNER,
)
