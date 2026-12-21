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
    object LegacyStockV2Positions : IntIdTable("MdtStockV2Positions") {
        val uid = varchar("uid", M.UID_LENGTH).index()
        val symbol = varchar("symbol", 16).index()
        val kind = varchar("kind", 16).default("LEVERAGE")
        val side = varchar("side", 8).default("LONG")
        val leverage = integer("leverage").default(1)
        val marginMdc = long("margin_mdc")
        val entryPriceMilli = long("entry_price_milli")
        val liqPriceMilli = long("liq_price_milli").default(0L)
        val takeProfitPct = integer("take_profit_pct").default(0)
        val stopLossPct = integer("stop_loss_pct").default(0)
        val openedPulse = long("opened_pulse").default(0L)
        val expirePulse = long("expire_pulse").default(0L)
        val status = varchar("status", 16).default("OPEN").index()
        val closePriceMilli = long("close_price_milli").default(0L)
        val realizedPnlMdc = long("realized_pnl_mdc").default(0L)
        val payoutMdc = long("payout_mdc").default(0L)
        val feeMdc = long("fee_mdc").default(0L)
        val regretUsed = bool("regret_used").default(false)
        val regretRefundMdc = long("regret_refund_mdc").default(0L)
        val note = varchar("note", 128).default("")
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val settledAt = timestamp("settled_at").nullable().default(null).index()
    }
    object LegacyStockV2Accounts : IdTable<String>("MdtStockV2Accounts") {
        override val id: Column<EntityID<String>> = varchar("uid", M.UID_LENGTH).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val cashMdc = long("cash_mdc").default(0L)
        val planTier = varchar("plan_tier", 16).default("FREE")
        val planCycle = varchar("plan_cycle", 16).default("NONE")
        val planExpiresAt = timestamp("plan_expires_at").nullable().default(null)
        val freeRegretLeft = integer("free_regret_left").default(0)
        val paidRegretUsed = integer("paid_regret_used").default(0)
        val quotaTransferEvents = text("quota_transfer_events").default("")
        val quotaTradeEvents = text("quota_trade_events").default("")
        val pnlEvents5h = text("pnl_events_5h").default("")
        val dayKey = varchar("day_key", 16).default("")
        val dayNetProfitMdc = long("day_net_profit_mdc").default(0L)
        val totalSpentSubMdc = long("total_spent_sub_mdc").default(0L)
        val lastIp = varchar("last_ip", 64).default("")
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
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

 SchemaUtils.create(LegacyStockV2Accounts,LegacyStockV2Positions)
 LegacyStockV2Accounts.insert{it[id]="account:1";it[cashMdc]=1234L;it[quotaTradeEvents]="10:200"}
 LegacyStockV2Positions.insert{it[uid]="account:1";it[symbol]="OLD";it[side]="SHORT";it[leverage]=100;it[marginMdc]=500;it[entryPriceMilli]=100000;it[liqPriceMilli]=100750}
 for (k in listOf(LegacyStockV2Accounts,LegacyStockV2Positions)) TableVersion.update(k,1)
 repeat(2) {TableVersion.check(M.StockV2Positions);TableVersion.check(M.StockV2Accounts)}
 val a=M.StockV2Accounts;val pos=M.StockV2Positions;val arow=a.selectAll().single();val prow=pos.selectAll().single()
 check(TableVersion.get(a)==2 && TableVersion.get(pos)==2)
 check(arow[a.cashMdc]==1234L && arow[a.quotaTradeEvents]=="10:200" && arow[a.debtOpenEvents5h].isEmpty())
 check(prow[pos.status]=="OPEN" && prow[pos.side]=="SHORT" && prow[pos.leverage]==100 && prow[pos.liqPriceMilli]==100750L && prow[pos.profitSurchargeBps]==0)
 println("PASS H2 phase2 migration: prior contract keeps 100x/liq/0bps; account funds, 5h quota kept, new debt history empty")
 println("PASS H2 migration: real v1 schema + row -> v2 twice, preserved prior day/balance/counters; new fields NULL/0")
 }
}
