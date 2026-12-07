package coreLibrary.extApi

import java.rmi.Remote
import java.rmi.registry.LocateRegistry
import java.rmi.registry.Registry
import java.rmi.server.UnicastRemoteObject
import java.util.concurrent.ConcurrentHashMap

val port by config.key(10099, "RPC,监听端口（仅开启网络RMI时使用）")
val enableNetworkRmi by config.key(false, "是否监听网络RMI端口；单机部署默认关闭，改用本机进程内直连以消除反序列化攻击面")

val host: String? = System.getenv("RPC_MASTER_HOST")
val isMaster = host == null

private val localServices = ConcurrentHashMap<String, Remote>()
private var registry: Registry? = null

onEnable {
    if (isMaster) {
        if (enableNetworkRmi) {
            val reg = LocateRegistry.createRegistry(port)
            registry = reg
            logger.info("RPC network server started on port $port")
            onDisable {
                runCatching { UnicastRemoteObject.unexportObject(reg, true) }
                registry = null
                localServices.clear()
                logger.info("RPC network server stopped")
            }
        } else {
            logger.info("RPC running in local in-process mode (network RMI disabled)")
            onDisable {
                localServices.clear()
            }
        }
    } else {
        logger.info("RPC started as client, host $host")
    }
}

inline fun <reified T : Remote> get(): T = get(T::class.java) as T
inline fun <reified T : Remote> register(noinline factory: () -> T) = register(T::class.java, factory)

fun <T : Remote> get(inf: Class<T>): Remote {
    if (isMaster) {
        localServices[inf.name]?.let { return it }
        return registry?.lookup(inf.name) ?: error("RPC service not registered: ${inf.name}")
    }
    val sp = host!!.split(":")
    val reg = LocateRegistry.getRegistry(sp[0], sp.getOrNull(1)?.toInt() ?: port)
    withContextClassloader(inf.classLoader) {
        return reg.lookup(inf.name)
    }
}

fun <T : Remote> register(inf: Class<T>, factory: () -> T) {
    check(inf.isInterface && Remote::class.java.isAssignableFrom(inf)) {
        "T must be a Remote interface"
    }
    val name = inf.name
    if (!isMaster) {
        logger.info("Ignore RPC service, not master: $name")
        return
    }
    val service = factory()
    localServices[name] = service
    val reg = registry
    if (enableNetworkRmi && reg != null) {
        if (service !is UnicastRemoteObject)
            UnicastRemoteObject.exportObject(service, port)
        reg.bind(name, service)
        logger.info("RPC network service registered: $name")
        service.thisContextScript().onDisable {
            localServices.remove(name, service)
            runCatching { reg.unbind(name) }
            runCatching { UnicastRemoteObject.unexportObject(service, true) }
        }
    } else {
        logger.info("RPC local service registered: $name")
        service.thisContextScript().onDisable {
            localServices.remove(name, service)
        }
    }
}
