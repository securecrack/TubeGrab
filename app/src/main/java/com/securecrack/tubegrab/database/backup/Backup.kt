package com.securecrack.tubegrab.database.backup

import com.securecrack.tubegrab.database.objects.CommandTemplate
import com.securecrack.tubegrab.database.objects.DownloadedVideoInfo
import com.securecrack.tubegrab.database.objects.OptionShortcut
import kotlinx.serialization.Serializable

@Serializable
data class Backup(
    val templates: List<CommandTemplate>? = null,
    val shortcuts: List<OptionShortcut>? = null,
    val downloadHistory: List<DownloadedVideoInfo>? = null,
)
