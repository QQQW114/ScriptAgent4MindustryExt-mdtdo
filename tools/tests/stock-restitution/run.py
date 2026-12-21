#!/usr/bin/env python3
"""Compile the actual StockV2Restitution, using production table definitions and an isolated H2 memory DB.
Usage: KOTLINC=/path/to/kotlinc/bin/kotlinc python3 tools/tests/stock-restitution/run.py /path/to/test-jars
Jars: exposed-{core,dao,java-time,jdbc} 0.59.0, h2 2.0.206, slf4j-api 2.x. No network or production settings used.
"""
import os, pathlib, shutil, subprocess, sys, tempfile
from pathlib import Path
HERE=Path(__file__).resolve().parent
ROOT=HERE.parents[2]
K=Path(os.environ.get("KOTLINC") or shutil.which("kotlinc") or "").resolve()
assert K.is_file(), "Set KOTLINC to kotlinc executable"
J=sorted(Path(sys.argv[1]).glob("*.jar"))
assert len(J)>=6, "Pass a directory with Exposed + JDBC/H2 and slf4j jars"
lib=K.parent.parent/'lib'
jars=J+[lib/f for f in ("kotlin-reflect.jar","kotlinx-coroutines-core-jvm.jar","kotlin-stdlib.jar")]
cp=os.pathsep.join(map(str,jars))
src=(ROOT/'scripts/wayzer/lib/MdtStorage.kt').read_text()
def body(before):
    start=src.index(before); a=src.index("{",start); depth=0
    for e in range(a,len(src)):
        depth+=(src[e]=="{")-(src[e]=="}")
        if not depth:return src[start:e+1]
    raise ValueError(before)
with tempfile.TemporaryDirectory() as tmp:
    d=Path(tmp); adapter=d/'MdtStorage.kt'
    # Copy exact schema and UID predicate from version under test; only the host DB bootstrap is substituted.
    schema='\n'.join(body("    object "+s+" :") for s in ("StockV2State","StockV2Accounts","StockV2Positions"))
    adapter.write_text("""package wayzer.lib
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.dao.id.*
import org.jetbrains.exposed.sql.javatime.*
import org.jetbrains.exposed.sql.transactions.transaction
interface WithUpgrade { val version: Int }
object MdtStorage {
 const val UID_LENGTH=128
 fun <T> inTransaction(block:Transaction.()->T):T = transaction { block() }
 fun <T> inStockTransaction(block:Transaction.()->T):T = transaction { block() }
 fun lockStockV2StateForRestitutionInTx(defaultFloorMdc:Long,todayKey:String):Long =
  StockV2State.selectAll().where { StockV2State.id eq "global" }.forUpdate().first()[StockV2State.payoutPoolMdc]
 fun lockStockAccountLifecycleInTx(uid:String):Boolean = isPersistentAccountUid(uid)
"""+schema+"\n"+body("    fun isPersistentAccountUid(")+"\n}")
    jar=d/'check.jar'
    subprocess.run([str(K),str(adapter),str(ROOT/'scripts/wayzer/lib/StockV2Restitution.kt'),
                    str(HERE/'StockRestitutionCheck.kt'),'-cp',cp,'-d',str(jar)],check=True)
    subprocess.run(['java','-cp',str(jar)+os.pathsep+cp,'wayzer.lib.StockRestitutionCheckKt'],check=True)
