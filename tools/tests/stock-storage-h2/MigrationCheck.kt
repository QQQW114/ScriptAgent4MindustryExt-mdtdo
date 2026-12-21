import wayzer.lib.MdtStorage as M
import coreLib.db.DBApi
import coreLib.db.DBApi.WithUpgrade
import org.jetbrains.exposed.dao.id.*
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.javatime.*
import org.jetbrains.exposed.sql.transactions.TransactionManager
import java.time.Instant
    object LegacyPool : IdTable<String>("MdtStockV2State") {
        override val id: Column<EntityID<String>> = varchar("key", 32).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val pulseSeq = long("pulse_seq").default(0L)
        val activeRoundMillis = long("active_round_millis").default(0L)
        val payoutPoolMdc = long("payout_pool_mdc").default(300L)
        val poolFloorDayKey = varchar("pool_floor_day_key", 16).default("")
        val totalBurnedMdc = long("total_burned_mdc").default(0L)
        val totalRecycledMdc = long("total_recycled_mdc").default(0L)
        val recentEventsJson = text("recent_events_json").default("[]")
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
    }
    object TableVersion : IdTable<String>("TableVersion") {
        override val id: Column<EntityID<String>> = varchar("table", 64).entityId()
        override val primaryKey = PrimaryKey(id)

        val version = integer("version")
        val updateDate = timestamp("time")

        fun get(table: Table): Int {
            val identity = TransactionManager.current().identity(table)
            return select(version).where { id eq identity }.firstOrNull()?.get(version) ?: 0
        }

        fun update(table: Table, versionV: Int) {
            val identity = TransactionManager.current().identity(table)
            if (get(table) == 0) {
                insert {
                    it[id] = identity
                    it[version] = versionV
                    it[updateDate] = Instant.now()
                }
            } else {
                update({ id eq identity }) {
                    it[version] = versionV
                    it[updateDate] = Instant.now()
                }
            }
        }

        fun check(table: Table) {
            val expectedVersion = (table as? WithUpgrade)?.version ?: 1
            val currentVersion = get(table)
            if (currentVersion >= expectedVersion) return

            exposedLogger.info("Do Database upgrade for $table: $currentVersion -> $expectedVersion")
            try {
                if (table is WithUpgrade) table.onUpgrade(currentVersion)
                else SchemaUtils.createMissingTablesAndColumns(table)
                update(table, expectedVersion)
            } catch (e: Throwable) {
                exposedLogger.error("Fail to do Database upgrade for $table: $currentVersion -> $expectedVersion", e)
                if (currentVersion == 0) throw e
            }
        }
    }
fun checkMigration(){
 DBApi.db.value=Database.connect("jdbc:h2:mem:migrate;MODE=MySQL;DB_CLOSE_DELAY=-1",driver="org.h2.Driver",user="sa",password="")
 M.inTransaction {
 SchemaUtils.create(LegacyPool,TableVersion)
 LegacyPool.insert { it[id]="global";it[payoutPoolMdc]=291;it[poolFloorDayKey]="2025-11-10";it[totalBurnedMdc]=19;it[totalRecycledMdc]=44 }
 TableVersion.update(LegacyPool,1)
 TableVersion.check(M.StockV2State)
 check(TableVersion.get(M.StockV2State)==2)
 val r=M.StockV2State.selectAll().single()
 val s=M.StockV2State
 check(r[s.payoutPoolMdc]==291L && r[s.poolFloorDayKey]=="2025-11-10" && r[s.totalBurnedMdc]==19L && r[s.totalRecycledMdc]==44L && r[s.refillRatioOverridePct]==null && r[s.totalDailyInjectedMdc]==0L)
 TableVersion.check(M.StockV2State);check(TableVersion.get(M.StockV2State)==2)
 println("PASS H2 migration: real v1 schema + row -> v2 twice, preserved prior day/balance/counters; new fields NULL/0")
 }
}
