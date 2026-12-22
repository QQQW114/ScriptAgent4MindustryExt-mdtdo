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
    // True pre-partition schema: changing current defaults first would not prove OLD rows are migrated.
    object LegacySpot : IntIdTable("MdtStockV2Holdings") {
        val uid = varchar("uid", M.UID_LENGTH)
        val symbol = varchar("symbol", 16)
        val shares = long("shares").default(0L)
        val avgCostMilli = long("avg_cost_milli").default(0L)
        val unlockPulse = long("unlock_pulse").default(0L)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
        val uniqueHolding = uniqueIndex(uid, symbol)
        val symbolIdx = index(isUnique = false, symbol)
    }
    object LegacyRatioAudit : IntIdTable("MdtStockV2PoolRatioAudit") {
        val actorUid = varchar("actor_uid", M.UID_LENGTH)
        val previousOverride = integer("previous_override").nullable()
        val newOverride = integer("new_override")
        val changedAt = timestamp("changed_at").defaultExpression(CurrentTimestamp)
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
 check(TableVersion.get(a)==2 && TableVersion.get(pos)==3 && prow[pos.poolKey]=="global")
 check(arow[a.cashMdc]==1234L && arow[a.quotaTradeEvents]=="10:200" && arow[a.debtOpenEvents5h].isEmpty())
 check(prow[pos.status]=="OPEN" && prow[pos.side]=="SHORT" && prow[pos.leverage]==100 && prow[pos.liqPriceMilli]==100750L && prow[pos.profitSurchargeBps]==0)
 val h=M.StockV2Holdings;val audit=M.StockV2PoolRatioAudit;val grants=M.StockV2PoolDailyGrants
 SchemaUtils.create(LegacySpot,LegacyRatioAudit,grants)
 LegacySpot.insert{it[uid]="account:1";it[symbol]="OLD";it[shares]=9;it[avgCostMilli]=12000;it[unlockPulse]=46}
 LegacyRatioAudit.insert{it[actorUid]="old-core";it[previousOverride]=35;it[newOverride]=65}
 grants.insert{it[id]="2025-11-10";it[beforeMdc]=-1709;it[grantMdc]=1000;it[afterMdc]=-709}
 s.update({s.id eq "global"}){it[payoutPoolMdc]=-709;it[refillRatioOverridePct]=65;it[totalDailyInjectedMdc]=1000}
 TableVersion.update(LegacySpot,1);TableVersion.update(LegacyRatioAudit,1)
 repeat(2){TableVersion.check(h);TableVersion.check(audit)}
 val lot=h.selectAll().single();val oldAudit=audit.selectAll().single()
 check(TableVersion.get(h)==2 && lot[h.poolKey]=="global" && lot[h.shares]==9L && lot[h.avgCostMilli]==12000L && lot[h.unlockPulse]==46L)
 check(TableVersion.get(audit)==2 && oldAudit[audit.poolKey]=="global" && oldAudit[audit.actorUid]=="old-core" && oldAudit[audit.newOverride]==65)
 SchemaUtils.create(*M.tables())
 }
 repeat(2){M.ensureStockV2Initialized(emptyList(),1000,"2025-11-10")}
 val after=M.loadStockV2MarketSnapshot()
 check(after.state.payoutPoolMdc == -709L && after.state.refillRatioOverridePct==65 && after.state.totalDailyInjectedMdc==1000L)
 val staff=after.poolState(M.StockPool.STAFF)
 check(staff.payoutPoolMdc==1000L && staff.totalDailyInjectedMdc==1000L && staff.refillRatioOverridePct==null)
 M.inTransaction {
 val grants=M.StockV2PoolDailyGrants
 val g=grants.selectAll().associateBy{it[grants.id].value}
 check(g.keys==setOf("2025-11-10","staff:2025-11-10"))
 check(g.getValue("2025-11-10")[grants.afterMdc]== -709L && g.getValue("staff:2025-11-10")[grants.beforeMdc]==0L)
 println("PASS partition migration: prior receipts/debt/ratio/audit/positions/spot costs kept in global; independent staff grant from zero, once")
 println("PASS H2 phase2 migration: prior contract keeps 100x/liq/0bps; account funds, 5h quota kept, new debt history empty")
 println("PASS H2 migration: real v1 schema + row -> v2 twice, preserved prior day/balance/counters; new fields NULL/0")
 }
 // A real v2 DB already carries the contract tax agreed at entry. Migrating ownership
 // must add only the new default: do not rewrite agreed tax or entry/liquidation data.
 DBApi.db.value=Database.connect("jdbc:h2:mem:migrate_contract_v2;MODE=MySQL;DB_CLOSE_DELAY=-1",driver="org.h2.Driver",user="sa",password="")
 M.inTransaction{
  SchemaUtils.create(LegacyStockV2Positions,TableVersion)
  exec("ALTER TABLE MdtStockV2Positions ADD COLUMN profit_surcharge_bps INT DEFAULT 0 NOT NULL")
  val id=LegacyStockV2Positions.insertAndGetId{it[uid]="account:2";it[symbol]="OLD";it[leverage]=2;it[marginMdc]=500;it[entryPriceMilli]=100000;it[liqPriceMilli]=57500}.value
  exec("UPDATE MdtStockV2Positions SET profit_surcharge_bps=77 WHERE id="+id)
  TableVersion.update(LegacyStockV2Positions,2)
  val p=M.StockV2Positions
  repeat(2){TableVersion.check(p)}
  val old=p.selectAll().single()
  check(TableVersion.get(p)==3 && old[p.poolKey]=="global" && old[p.profitSurchargeBps]==77 && old[p.liqPriceMilli]==57500L && old[p.status]=="OPEN")
  println("PASS partition migration from actual v2 position: non-default contracted tax, liquidation price and original group kept after two checks")
 }

}
