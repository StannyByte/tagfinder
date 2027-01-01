package dev.stannybyte.tiledogs

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class TrackerOrderingTest {
    private fun legacy(index: Int): JSONObject = JSONObject()
        .put("dogId", "00000000-0000-4000-8000-00000000000$index")
        .put("name", "Item $index")
        .put("transportId", "000000000000000$index")
        .put("title", "Synthetic")
        .put("authKey",Base64.getEncoder().encodeToString(ByteArray(16){index.toByte()}))

    @Test fun legacyArrayOrderMigratesAndMovedOrderRoundTripsWithoutNewFields() {
        val original = JSONArray().put(legacy(1)).put(legacy(2)).put(legacy(3))
            .toString().toByteArray()
        val rows = CollarVaultCodec.decode(original)
        original.fill(0)
        try {
            assertEquals(listOf("Item 1","Item 2","Item 3"),rows.map{it.dog.name})
            val reordered=DogMutations.move(rows,rows[2].dog.id,-1)
            assertEquals(listOf("Item 1","Item 3","Item 2"),reordered.map{it.dog.name})
            assertSame(rows[2],reordered[1])
            assertSame(rows[2].grant,reordered[1].grant)
            assertEquals(rows[2].dog.assignmentRevision,reordered[1].dog.assignmentRevision)
            val encoded=CollarVaultCodec.encode(reordered)
            try {
                val restored=CollarVaultCodec.decode(encoded)
                try { assertEquals(reordered.map{it.dog},restored.map{it.dog}) }
                finally { restored.forEach{it.close()} }
            } finally { encoded.fill(0) }
        } finally { rows.forEach{it.close()} }
    }

    @Test fun orderingPreservedThroughReplaceAddAndRemoveAndRejectsInvalidMoves() {
        val rows=CollarVaultCodec.decode(JSONArray().put(legacy(1)).put(legacy(2)).put(legacy(3))
            .toString().toByteArray())
        val fresh=CollarGrant("0000000000000004","Fresh",null,ByteArray(16){4}, AccountTrackerRole.OWNER)
        val added=CollarGrant("0000000000000005","Added",null,ByteArray(16){5}, AccountTrackerRole.OWNER)
        try{
            val moved=DogMutations.move(rows,rows[1].dog.id,-1)
            assertSame(moved,DogMutations.move(moved,moved.first().dog.id,-1))
            assertSame(moved,DogMutations.move(moved,moved.last().dog.id,1))
            assertThrows(IllegalArgumentException::class.java){DogMutations.move(moved,"missing",-1)}
            assertThrows(IllegalArgumentException::class.java){DogMutations.move(moved,moved[0].dog.id,0)}
            val replaced=DogMutations.replace(moved,moved[0].dog.id,fresh)
            assertEquals(moved.map{it.dog.id},replaced.map{it.dog.id})
            assertEquals(fresh.id,replaced[0].grant.id)
            val expanded=DogMutations.mergeAuthorised(replaced,listOf(added))
            assertEquals(replaced.map{it.dog.id},expanded.dropLast(1).map{it.dog.id})
            val removed=DogMutations.remove(expanded,moved[1].dog.id)
            assertEquals(expanded.filter{it.dog.id!=moved[1].dog.id}.map{it.dog.id},removed.map{it.dog.id})
        }finally{rows.forEach{it.close()};fresh.close();added.close()}
    }
}
