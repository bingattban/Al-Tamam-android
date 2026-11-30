package com.altamam.app.ui.compose
import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.ColumnScope
@Composable fun AlTamamTheme(content: @Composable () -> Unit) {}
@Composable fun TamamScreen(title: String, subtitle: String, content: @Composable ColumnScope.() -> Unit) {}
@Composable fun TamamCard(content: @Composable ColumnScope.() -> Unit) {}

@Composable fun <T> TamamRosterTable(rows: List<T>, columns: List<Pair<String, Int>>, modifier: androidx.compose.ui.Modifier = androidx.compose.ui.Modifier, key: (T) -> Any, rowContent: @Composable (Int, T) -> Unit) {}
@Composable fun TamamRosterCell(value: String, width: Int, header: Boolean = false, maxLines: Int = Int.MAX_VALUE) {}

internal enum class TamamBannerTone { INFO, WARNING, DANGER, SUCCESS }
@Composable internal fun TamamSectionHeader(title: String, iconRes: Int? = null) {}
@Composable internal fun TamamBanner(title: String, message: String, tone: TamamBannerTone = TamamBannerTone.INFO) {}
