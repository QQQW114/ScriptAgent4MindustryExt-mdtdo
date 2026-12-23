"""Run the full offline H2 suite or just the admission checks on local PostgreSQL.
Usage: python tools/tests/stock-storage-h2/run.py /path/to/dependency-jars [--postgres]
Requires Exposed 0.59.0 (core/dao/jdbc/java-time), slf4j-api, Kotlin and H2 2.0.206 or pgJDBC 42.7.5.
--postgres uses PGPORT, PGUSER and PGPASSWORD for 127.0.0.1/mdtdo_stock_test only.
Use a disposable test database and a role allowed to create schemas. All data is synthetic.
"""
import os, shutil, subprocess, sys, tempfile
from pathlib import Path
HERE=Path(__file__).resolve().parent
ROOT=Path(os.environ.get('STOCK_SOURCE_ROOT', HERE.parents[2])).resolve()
if len(sys.argv)<2 or sys.argv[2:] not in ([],["--postgres"]):sys.exit(__doc__)
L=Path(sys.argv[1]).resolve()
def matches(glob):return sorted(L.glob(glob),reverse=True)
def one(glob):
    found=matches(glob)
    if not found:sys.exit("Missing prerequisite: "+glob)
    return found[0]
jars=[one(g) for g in ("exposed-core*.jar","exposed-dao*.jar","exposed-jdbc*.jar","exposed-java-time*.jar","slf4j-api*.jar")]
if sys.argv[2:]:
    jars.append(one("postgresql-[0-9]*.jar"))
else:
    h2=[j for j in matches('h2*.jar') if 'mvstore' not in j.name]
    if not h2:sys.exit("H2 JDBC engine is required")
    jars.append(h2[0])
kc=os.environ.get("KOTLINC") or shutil.which("kotlinc")
java=os.environ.get("JAVA") or shutil.which("java")
if kc:
    k=Path(kc).resolve();lib=k.parent.parent/"lib"
    cp=os.pathsep.join(map(str,jars+[lib/"kotlinx-coroutines-core-jvm.jar",lib/"kotlin-reflect.jar"]))
    compile=[str(k)]
    run=[str(k.parent/("kotlin.bat" if os.name=="nt" else "kotlin"))]
else:
    if not java:sys.exit("Set JAVA to java.exe or set KOTLINC")
    runtime=[one(g) for g in ("kotlin-stdlib-[0-9]*.jar","kotlin-reflect-*.jar","kotlinx-coroutines-core-jvm-*.jar","annotations-*.jar")]
    cp=os.pathsep.join(map(str,jars+runtime))
    compiler=[one("kotlin-compiler-[0-9]*.jar"),one("kotlin-script-runtime-*.jar")]+runtime
    compile=[java,"-Dfile.encoding=UTF-8","-Xmx1536m","-cp",os.pathsep.join(map(str,compiler)),"org.jetbrains.kotlin.cli.jvm.K2JVMCompiler","-no-stdlib","-no-reflect"]
    run=[java,"-Dfile.encoding=UTF-8"]
core=ROOT/"scripts"/"wayzer"/"lib"
script=(ROOT/"scripts"/"wayzer"/"user"/"stockMarket.kts").read_text(encoding='utf-8')
def fun(name):
    i=script.index("private fun "+name+"("); end=script.index("\n}",i)+2
    return script[i:end]
def declaration(prefix):
    i=script.index(prefix)
    return script[i:script.index("\n)",i)+2]
with tempfile.TemporaryDirectory() as t:
    tmp=Path(t); main=tmp/"Run.kt"
    body=(HERE/"StockStorageCheck.kt").read_text(encoding='utf-8')
    body+="\n"+(HERE/"Phase2Checks.kt.inc").read_text(encoding='utf-8')+"\n"
    assert body.count(" phase2Checks()\n")==1, "partition test entry point missing"
    body=body.replace(" phase2Checks()\n"," phase2Checks()\n partitionChecks()\n")
    body+="\n"+(HERE/"PartitionChecks.kt.inc").read_text(encoding='utf-8')+"\n"
    assert body.count(" partitionChecks()\n")==1
    body=body.replace(" partitionChecks()\n"," partitionChecks()\n admissionChecks()\n")
    body+="\n"+(HERE/"AdmissionChecks.kt.inc").read_text(encoding="utf-8")+"\n"
    body=body.replace(" admissionChecks()\n"," admissionChecks()\n personalRiskChecks()\n")
    body+="\n"+(HERE/"PersonalRiskChecks.kt.inc").read_text(encoding="utf-8")+"\n"
    body+="\n"+declaration("private data class StockV2EventScript(")
    body+="\n"+declaration("private val EVENT_SCRIPTS:")
    functions=("calcLeverageProfitTax","calcSpotSellFee","ceilPercent","naturalLogCap","exactUniformCosh","eventWeights","eventLogImpulse")
    main.write_text(body+"\n"+"\n".join(fun(n) for n in functions),encoding="utf-8")
    files=[HERE/(n+".kt") for n in ("DB","Get","Json","Map","Player","MigrationCheck")]
    files.extend(core/(n+".kt") for n in ("MdtStorage","StockV2Restitution","StockV2PoolMath","StockV2DebtRisk"))
    jar=tmp/"run.jar"
    subprocess.run([*compile,"-cp",cp,*files,main,"-d",jar],check=True)
    subprocess.run([*run,"-cp",str(jar)+os.pathsep+cp,"RunKt",*sys.argv[2:]],check=True)
