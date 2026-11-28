package io.github.odnwks.mimir.ui

import io.github.odnwks.mimir.BuildConfig

/**
 * The version as a person reads it (owner, 2026-11-28: "an asterisk and change number next to the version number
 * in the about, that way I know something has been changed"): a build put on the phone between releases says
 * "0.11 *9", the ninth change after 0.11; a released version says "0.11". Only for showing: comparing versions
 * and telling the PC use the plain version.
 */
fun versionShown(version: String, change: Int = BuildConfig.CHANGE): String = if (change > 0) "$version *$change" else version
