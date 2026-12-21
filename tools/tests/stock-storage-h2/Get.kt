package coreLibrary.lib
import coreLib.db.DbRef
fun DbRef.get()=requireNotNull(value)
