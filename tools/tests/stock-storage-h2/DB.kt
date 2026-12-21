package coreLib.db
import org.jetbrains.exposed.sql.*
class DbRef(var value:Database?=null)
object DBApi{
 val db=DbRef()
 interface WithUpgrade{val version:Int;fun onUpgrade(oldVersion:Int){SchemaUtils.createMissingTablesAndColumns(this as Table)}}
 fun isPostgreSql()=false
}
