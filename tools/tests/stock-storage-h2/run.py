"""Run real MdtStorage + compensation/stock math + H2, without a live server or network.
Usage: KOTLINC=/path/to/kotlinc python3 tools/tests/stock-storage-h2/run.py /path/to/dependency-jars
Exposed 0.59.0 (core/dao/jdbc/java-time), slf4j-api, H2 2.0.206; Kotlin 2.2.21. All data is synthetic.
"""
import os, pathlib, shutil, subprocess, sys, tempfile
from pathlib import Path
HERE=Path(__file__).resolve().parent
ROOT=Path(os.environ.get('STOCK_SOURCE_ROOT', HERE.parents[2])).resolve()
K=Path(os.environ.get("KOTLINC") or shutil.which("kotlinc") or "").resolve()
if not K.is_file(): sys.exit("Set KOTLINC to a Kotlin compiler executable")
jars=sorted(Path(sys.argv[1]).resolve().glob("*.jar"))
if len(jars)<6:sys.exit("Provide the documented dependency jars")
lib=K.parent.parent/"lib"
cp=os.pathsep.join(str(j) for j in jars+[lib/"kotlinx-coroutines-core-jvm.jar",lib/"kotlin-reflect.jar"])
core=ROOT/"scripts"/"wayzer"/"lib"
script=(ROOT/"scripts"/"wayzer"/"user"/"stockMarket.kts").read_text()
def fun(name):
    i=script.index("private fun "+name+"("); end=script.index("\n}",i)+2
    return script[i:end]
with tempfile.TemporaryDirectory() as t:
    tmp=Path(t); main=tmp/"Run.kt"
    body=(HERE/"StockStorageCheck.kt").read_text().replace("fun main(){","fun main(){\n checkMigration()\n")
    main.write_text(body+"\n"+"\n".join(fun(n) for n in ("calcLeverageProfitTax","calcSpotSellFee","ceilPercent")))
    files=[HERE/(n+".kt") for n in ("DB","Get","Json","Map","Player","MigrationCheck")]
    files.extend(core/(n+".kt") for n in ("MdtStorage","StockV2Restitution","StockV2PoolMath"))
    jar=tmp/"run.jar"
    subprocess.run([K,"-cp",cp,*files,main,"-d",jar],check=True)
    subprocess.run([K.parent/("kotlin.bat" if os.name=="nt" else "kotlin"),"-cp",str(jar)+os.pathsep+cp,"RunKt"],check=True)
