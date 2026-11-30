package com.example.farsend.platform

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

actual fun nowLogTimestamp(): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.JAPAN).format(Date())

actual fun formatDateTime(epochMillis: Long): String =
    SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.JAPAN).format(Date(epochMillis))

actual fun epochMillis(): Long = System.currentTimeMillis()
