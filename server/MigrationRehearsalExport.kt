package com.altamam.app.data.local

import java.time.LocalDate
import java.util.UUID

/** Synthetic data only, host JVM; never grants authority or writes to the destination. */
internal object MigrationRehearsalExport {
    fun export(scope: MigrationIdentityMap.Scope, snapshot: MigrationSourceSnapshot.Snapshot,
        snapshotId: UUID, bindings: List<MigrationFieldProjection.AccountBinding>,
        authors: Map<String,String>, archive: Set<String>, day: LocalDate, commitment: ByteArray): ByteArray {
        check(snapshot.tables.getValue("system_meta").any {
            it.fields["meta_key"] == "dataset_kind" && it.fields["meta_value"] == "DEMO_LOCAL_ONLY"
        })
        val approved = MigrationIntegratedReview.approve(scope,snapshot){}
        val expected = MigrationCalendarPreview.reviewAllWithCalendar(approved,snapshot,snapshotId,bindings,authors,archive,day){}
        val all = linkedMapOf<String,List<MigrationSourceSnapshot.Row>>()
        for (p in listOf(
            MigrationFieldProjection.preview(approved,snapshot,snapshotId){},
            MigrationFieldProjection.operationalPreview(approved,snapshot){},
            MigrationFieldProjection.accountGrantPreview(approved,snapshot,bindings,authors,archive){},
            MigrationFieldProjection.activeAttendanceEvidencePreview(approved,snapshot,snapshotId){},
            MigrationFieldProjection.originalHistoryPreview(approved,snapshot,snapshotId){},
            MigrationFieldProjection.reminderEvidencePreview(approved,snapshot,snapshotId){},
            MigrationFieldProjection.importEvidencePreview(approved,snapshot,snapshotId){},
            MigrationFieldProjection.sourceEvidencePreview(approved,snapshot,snapshotId){},
            MigrationCalendarPreview.preview(approved,snapshot,day){}
        )) for ((table,rows) in p.tables) check(all.put(table,rows)==null)
        check(all.mapValues { it.value.size } == expected && all.size == 30)
        fun quote(s: String): String = buildString {
            append('"'); for (c in s) when(c) {
                '"' -> append("\\\""); '\\' -> append("\\\\")
                else -> if(c.code < 32) append("\\u%04x".format(c.code)) else append(c)
            }; append('"')
        }
        fun cell(v: Any?): String = when(v) {
            null -> "null"; is String -> quote(v); is Long, is Int, is Boolean -> v.toString()
            else -> error("unsupported rehearsal cell")
        }
        val out = buildString {
            append("{\"format\":\"AT-REHEARSAL-1\",\"organization\":"); append(quote(scope.organization.toString()))
            append(",\"snapshot\":"); append(quote(snapshotId.toString()))
            append(",\"commitment\":"); append(quote(commitment.joinToString(""){ "%02x".format(it.toInt() and 255) }))
            append(",\"tables\":{")
            all.entries.forEachIndexed { i,(table,rows) ->
                if(i>0) append(','); append(quote(table)); append(":[")
                rows.forEachIndexed { j,row ->
                    if(j>0) append(','); append('{')
                    row.fields.entries.forEachIndexed { k,(name,value) ->
                        if(k>0) append(','); append(quote(name)); append(':'); append(cell(value))
                    }; append('}')
                }; append(']')
            }; append("}}")
        }.toByteArray(Charsets.UTF_8)
        check(out.size <= 96*1024*1024)
        return out
    }
}
