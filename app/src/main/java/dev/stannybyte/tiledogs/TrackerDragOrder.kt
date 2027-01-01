package dev.stannybyte.tiledogs

/** Drop at a visible target's slot; unknown or stale IDs leave order unchanged. */
internal object TrackerDragOrder {
    fun move(ids:List<String>,from:String,to:String):List<String>{
        val source=ids.indexOf(from)
        val target=ids.indexOf(to)
        if(source<0||target<0||source==target||ids.toSet().size!=ids.size)return ids
        return ids.toMutableList().apply{add(target,removeAt(source))}
    }
}
