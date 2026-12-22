"""Run real MdtStorage + compensation/stock math + H2, without a live server or network.
Usage: KOTLINC=/path/to/kotlinc python3 tools/tests/stock-storage-h2/run.py /path/to/dependency-jars
Exposed 0.59.0 (core/dao/jdbc/java-time), slf4j-api, H2 2.0.206; Kotlin 2.2.21. All data is synthetic.
"""
import os, pathlib, shutil, subprocess, sys, tempfile
from pathlib import Path
HERE=Path(__file__).resolve().parent
ROOT=Path(os.environ.get('STOCK_SOURCE_ROOT', HERE.parents[2])).resolve()
L=Path(sys.argv[1]).resolve()
def matches(glob):return sorted(L.glob(glob),reverse=True)
def one(glob):
    found=matches(glob)
    if not found:sys.exit("Missing prerequisite: "+glob)
    return found[0]
jars=[one(g) for g in ("exposed-core*.jar","exposed-dao*.jar","exposed-jdbc*.jar","exposed-java-time*.jar","h2*.jar","slf4j-api*.jar")]
h2=[j for j in matches('h2*.jar') if 'mvstore' not in j.name]
if not h2:sys.exit("H2 JDBC engine is required")
jars[4]=h2[0]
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
with tempfile.TemporaryDirectory() as t:
    tmp=Path(t); main=tmp/"Run.kt"
    body=(HERE/"StockStorageCheck.kt").read_text(encoding='utf-8').replace("fun main(){","fun main(){\n checkMigration()\n")
    body+="\n"+(HERE/"Phase2Checks.kt.inc").read_text(encoding='utf-8')+"\n"
    assert body.count(" phase2Checks()\n")==1, "partition test entry point missing"
    body=body.replace(" phase2Checks()\n"," phase2Checks()\n partitionChecks()\n")
    body+="\n"+(HERE/"PartitionChecks.kt.inc").read_text(encoding='utf-8')+"\n"
    assert body.count(" partitionChecks()\n")==1
    body=body.replace(" partitionChecks()\n"," partitionChecks()\n admissionChecks()\n")
    body+="\n"+(HERE/"AdmissionChecks.kt.inc").read_text(encoding="utf-8")+"\n"
    body=body.replace(" admissionChecks()\n"," admissionChecks()\n personalRiskChecks()\n")
    body+="\n"+(HERE/"PersonalRiskChecks.kt.inc").read_text(encoding="utf-8")+"\n"
    main.write_text(body+"\n"+"\n".join(fun(n) for n in ("calcLeverageProfitTax","calcSpotSellFee","ceilPercent")),encoding="utf-8")
    files=[HERE/(n+".kt") for n in ("DB","Get","Json","Map","Player","MigrationCheck")]
    files.extend(core/(n+".kt") for n in ("MdtStorage","StockV2Restitution","StockV2PoolMath","StockV2DebtRisk"))
    jar=tmp/"run.jar"
    subprocess.run([*compile,"-cp",cp,*files,main,"-d",jar],check=True)
    subprocess.run([*run,"-cp",str(jar)+os.pathsep+cp,"RunKt"],check=True)
