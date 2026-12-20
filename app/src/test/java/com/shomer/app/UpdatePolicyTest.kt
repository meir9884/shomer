package com.shomer.app

import org.junit.Assert.*
import org.junit.Test

class UpdatePolicyTest {
    @Test fun onlyNewerSamePackageSameSigner() {
        val key = setOf("first")
        fun ok(name: String = "com.shomer.app", version: Long = 22, keys: Set<String> = key) =
            UpdatePolicy.accepts(name,21,version,key,keys)
        assertTrue(ok())
        assertFalse(ok("other"))
        assertFalse(ok(version=21))
        assertFalse(ok(version=20))
        assertFalse(ok(keys=setOf("other")))
        assertFalse(ok(keys=emptySet()))
        assertFalse(UpdatePolicy.accepts("com.shomer.app",21,22,emptySet(),emptySet()))
    }
}
