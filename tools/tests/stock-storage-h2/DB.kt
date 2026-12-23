package coreLib.db
import org.jetbrains.exposed.sql.*
import java.sql.DriverManager
import java.util.UUID
class DbRef(var value:Database?=null)
object DBApi{
 val db=DbRef()
 interface WithUpgrade{val version:Int;fun onUpgrade(oldVersion:Int){SchemaUtils.createMissingTablesAndColumns(this as Table)}}
 private var newPgFixture:(()->Database)?=null
 fun isPostgreSql()=newPgFixture!=null
 fun fixtureDatabase(tag:String)=newPgFixture?.invoke() ?: Database.connect(
     "jdbc:h2:mem:stage2_"+tag+";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",driver="org.h2.Driver",user="sa",password="")

 @OptIn(ExperimentalKeywordApi::class)
 fun withPostgresFixtures(checks:()->Unit) {
   val port=(System.getenv("PGPORT") ?: "5432").toInt()
   require(port in 1..65535)
   val url="jdbc:postgresql://127.0.0.1:$port/mdtdo_stock_test"
   val user=requireNotNull(System.getenv("PGUSER")) { "Set PGUSER to a local test role" }
   val password=System.getenv("PGPASSWORD").orEmpty()
   DriverManager.getConnection(url,user,password).use { control ->
     control.createStatement().use { ddl ->
       val schemas=mutableListOf<String>()
       try {
         newPgFixture={
           // Only schemas successfully created here are used and dropped. No public fallback.
           val schema="stock_"+UUID.randomUUID().toString().replace("-","")
           ddl.execute("CREATE SCHEMA $schema")
           schemas.add(schema)
           Database.connect("$url?currentSchema=$schema",driver="org.postgresql.Driver",user=user,password=password,
               setupConnection={check(it.schema==schema) { "Unexpected PostgreSQL fixture schema" }},
               databaseConfig=DatabaseConfig { preserveKeywordCasing=true })
         }
         checks()
       } finally {
         newPgFixture=null
         if(schemas.isNotEmpty()) ddl.execute("DROP SCHEMA "+schemas.joinToString(",")+" CASCADE")
       }
     }
   }
 }
}
