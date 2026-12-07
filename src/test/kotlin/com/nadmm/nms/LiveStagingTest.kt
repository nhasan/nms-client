package com.nadmm.nms

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * A full load, then a change poll, from the NMS API named in `.env`, into a
 * throwaway Postgres. Only with `./gradlew test --tests '*LiveStagingTest' -Pnms.live=true`:
 * NMS allows one full load a day, and CI has no credentials.
 */
class LiveStagingTest {
    @Test
    fun fullLoadThenChanges() {
        assumeTrue(System.getProperty("nms.live") == "true", "Run with -Pnms.live=true to call NMS")
        val env = File(".env").readLines()
            .filter { '=' in it && !it.trimStart().startsWith("#") }
            .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }
        EmbeddedPostgres.start().use { pg ->
            val store = NotamStore { pg.postgresDatabase.connection }
            store.ensureSchema()
            val client = NmsClient(env.getValue("NMS_BASE_URL"), env.getValue("NMS_CLIENT_ID"), env.getValue("NMS_CLIENT_SECRET"))
            val syncer = Syncer(client, store, Duration.ofHours(24))

            val started = System.nanoTime()
            syncer.runOnce()
            val loaded = store.count()
            println("LIVE full load: $loaded NOTAMs in ${(System.nanoTime() - started) / 1_000_000_000}s")
            report(pg)
            assertTrue(loaded > 1000, "a full load should hold thousands of NOTAMs")

            syncer.runOnce()
            println("LIVE after a change poll: ${store.count()} NOTAMs")
        }
    }

    private fun report(pg: EmbeddedPostgres) = pg.postgresDatabase.connection.use { conn ->
        fun query(sql: String) = conn.createStatement().use { st ->
            st.executeQuery(sql).use { rs ->
                buildList { while (rs.next()) add((1..rs.metaData.columnCount).joinToString(" ") { "${rs.getObject(it)}" }) }
            }
        }
        println("LIVE classifications: " + query("select classification, count(*) from notams group by 1 order by 2 desc"))
        println("LIVE without notamid: " + query("select count(*) from notams where notamid is null"))
        println("LIVE with a cross-over: " + query("select count(*) from notams where xovernotamid is not null"))
        println("LIVE estimated ends: " + query("select count(*) from notams where validtoestimated = 'Y'"))
        println("LIVE permanent: " + query("select count(*) from notams where validtotimestamp is null"))
        println("LIVE status: " + query("select status, count(*) from notams group by 1"))
        println("LIVE sample: " + query("select classification, notamid, locationdesignator, icaolocation, xovernotamid, left(notamtext, 50) from notams where xovernotamid is not null limit 2"))
    }
}
