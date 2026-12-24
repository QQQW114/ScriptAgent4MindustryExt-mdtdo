package coreLibrary.lib

/** Immutable operator-selected JVM deployment role. Never derived from player or database state. */
object MdtDeploymentRole {
    val isMain: Boolean = when (System.getProperty("mdt.server.role")) {
        null, "main" -> true
        "sub" -> false
        else -> error("Invalid mdt.server.role: expected main or sub")
    }
}
