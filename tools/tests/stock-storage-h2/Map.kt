package arc.struct
class ObjectMap<K,V>{private val m=linkedMapOf<K,V>(); fun put(k:K,v:V){m[k]=v}; fun entries()=m.entries }
