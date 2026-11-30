package com.altamam.app.ui.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Readable roster grid: header stays visible while rows scroll. */
@Composable
internal fun <T> TamamRosterTable(
    rows: List<T>, columns: List<Pair<String, Int>>, modifier: Modifier = Modifier,
    key: (T) -> Any, rowContent: @Composable RowScope.(Int, T) -> Unit
) {
    val ext = LocalAlTamamColors.current
    val width = columns.sumOf { it.second }.dp
    val horizontal = rememberScrollState()
    Surface(modifier = modifier.fillMaxWidth(), shape = MaterialTheme.shapes.small,
        border = androidx.compose.foundation.BorderStroke(TamamDesignTokens.borderWidth, ext.cardBorder)) {
        Column(Modifier.fillMaxSize().horizontalScroll(horizontal).width(width)) {
            Row(Modifier.fillMaxWidth().background(ext.headerBg), verticalAlignment = Alignment.CenterVertically) {
                columns.forEach { (label, size) -> TamamRosterCell(label, size, header = true) }
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                itemsIndexed(rows, key = { _, item -> key(item) }) { index, item ->
                    Row(Modifier.fillMaxWidth().background(if (index % 2 == 0) MaterialTheme.colorScheme.surface else ext.tableStripe)
                        .heightIn(min = TamamDesignTokens.rosterRowMinHeight), verticalAlignment = Alignment.CenterVertically) {
                        rowContent(index, item)
                    }
                    HorizontalDivider(color = ext.cardBorder, thickness = TamamDesignTokens.rosterDividerWidth)
                }
            }
        }
    }
}

@Composable
internal fun TamamRosterCell(value: String, width: Int, header: Boolean = false, maxLines: Int = Int.MAX_VALUE) {
    val ext = LocalAlTamamColors.current
    Box(Modifier.width(width.dp).heightIn(min = TamamDesignTokens.rosterCellMinHeight).padding(horizontal = TamamDesignTokens.rosterCellHorizontal, vertical = TamamDesignTokens.rosterCellVertical), contentAlignment = Alignment.Center) {
        Text(value, textAlign = TextAlign.Center, maxLines = maxLines, overflow = TextOverflow.Ellipsis,
            style = if (header) MaterialTheme.typography.labelLarge else MaterialTheme.typography.bodySmall,
            color = if (header) ext.headerContent else MaterialTheme.colorScheme.onSurface)
    }
}
