package com.vray.vpn.service

import org.junit.Assert.*
import org.junit.Test

class WarpRangePolicyTest {

    @Test
    fun acceptsSingleIpv4() {
        val policy = WarpRangePolicy.parse("162.159.198.1")

        assertNotNull(policy)
        assertEquals(1L, policy!!.totalIps)
        assertTrue(policy.containsPeer("162.159.198.1:443"))
    }

    @Test
    fun acceptsMinimumAndMaximumCidrPrefixes() {
        val minimum = WarpRangePolicy.parse("162.159.192.0/22")
        val maximum = WarpRangePolicy.parse("162.159.198.1/32")

        assertNotNull(minimum)
        assertEquals(1024L, minimum!!.totalIps)

        assertNotNull(maximum)
        assertEquals(1L, maximum!!.totalIps)
    }

    @Test
    fun rejectsCidrOutsideApprovedPrefixRange() {
        assertNull(WarpRangePolicy.parse("162.159.198.0/21"))
        assertNull(WarpRangePolicy.parse("162.159.198.0/33"))
        assertNull(WarpRangePolicy.parse("162.159.198.0/16"))
    }

    @Test
    fun canonicalCidrMembershipUsesNetworkAddress() {
        val policy = WarpRangePolicy.parse("162.159.198.25/24")!!

        assertTrue(policy.containsPeer("162.159.198.1:443"))
        assertTrue(policy.containsPeer("162.159.198.255:443"))
        assertFalse(policy.containsPeer("162.159.199.1:443"))
    }

    @Test
    fun acceptsStartEndRange() {
        val policy = WarpRangePolicy.parse(
            "162.159.198.1-162.159.198.50"
        )

        assertNotNull(policy)
        assertEquals(50L, policy!!.totalIps)
        assertTrue(policy.containsPeer("162.159.198.1:443"))
        assertTrue(policy.containsPeer("162.159.198.50:443"))
        assertFalse(policy.containsPeer("162.159.198.51:443"))
    }

    @Test
    fun rejectsReversedStartEndRange() {
        assertNull(
            WarpRangePolicy.parse(
                "162.159.198.50-162.159.198.1"
            )
        )
    }

    @Test
    fun rejectsStartEndRangeAbove1024Addresses() {
        assertNull(
            WarpRangePolicy.parse(
                "162.159.192.0-162.159.196.0"
            )
        )
    }

    @Test
    fun acceptsExactly1024Addresses() {
        val policy = WarpRangePolicy.parse(
            "162.159.192.0-162.159.195.255"
        )

        assertNotNull(policy)
        assertEquals(1024L, policy!!.totalIps)
    }

    @Test
    fun acceptsAllowedPorts() {
        val defaultPort = WarpRangePolicy.parse(
            "162.159.198.1"
        )!!

        val alternatePort = WarpRangePolicy.parse(
            "162.159.198.1:4500"
        )!!

        assertTrue(defaultPort.containsPeer("162.159.198.1:443"))
        assertFalse(defaultPort.containsPeer("162.159.198.1:4500"))

        assertTrue(alternatePort.containsPeer("162.159.198.1:4500"))
        assertFalse(alternatePort.containsPeer("162.159.198.1:443"))
    }

    @Test
    fun rejectsUnsupportedPorts() {
        assertNull(WarpRangePolicy.parse("162.159.198.1:80"))
        assertNull(WarpRangePolicy.parse("162.159.198.1:2408"))
        assertNull(WarpRangePolicy.parse("162.159.198.1:65536"))
    }

    @Test
    fun rejectsIpv6() {
        assertNull(WarpRangePolicy.parse("2001:db8::1"))
    }

    @Test
    fun rejectsMalformedIpv4() {
        assertNull(WarpRangePolicy.parse("999.1.1.1"))
        assertNull(WarpRangePolicy.parse("162.159.198"))
        assertNull(WarpRangePolicy.parse("162.159.198.1.2"))
        assertNull(WarpRangePolicy.parse("162.159.-1.1"))
    }

    @Test
    fun rejectsEveryApprovedBogonBlock() {
        val bogons = listOf(
            "0.0.0.0",
            "10.0.0.1",
            "100.64.0.1",
            "127.0.0.1",
            "169.254.1.1",
            "172.16.0.1",
            "192.0.0.1",
            "192.0.2.1",
            "192.88.99.1",
            "192.168.1.1",
            "198.18.0.1",
            "198.51.100.1",
            "203.0.113.1",
            "224.0.0.1",
            "240.0.0.1",
            "255.255.255.255"
        )

        bogons.forEach { ip ->
            assertNull(
                "Bogon accepted: $ip",
                WarpRangePolicy.parse(ip)
            )
        }
    }

    @Test
    fun rejectsAnyRangeOverlappingBogon() {
        assertNull(
            WarpRangePolicy.parse("192.0.0.0/22")
        )

        assertNull(
            WarpRangePolicy.parse(
                "192.168.0.1-192.168.0.2"
            )
        )

        assertNull(
            WarpRangePolicy.parse(
                "162.159.198.1-192.168.0.1"
            )
        )
    }

    @Test
    fun acceptsAddressImmediatelyOutsideBogon() {
        val policy = WarpRangePolicy.parse("192.0.3.1")

        assertNotNull(policy)
        assertTrue(policy!!.containsPeer("192.0.3.1:443"))
    }

    @Test
    fun rejectsMoreThanEightEntries() {
        val input = (1..9).joinToString(",") {
            "162.159.198.$it"
        }

        assertNull(WarpRangePolicy.parse(input))
    }

    @Test
    fun rejectsRawInputOver512Characters() {
        val input = "162.159.198.1" +
            " ".repeat(512)

        assertNull(WarpRangePolicy.parse(input))
    }

    @Test
    fun acceptsExactly4096Addresses() {
        val input = listOf(
            "162.159.192.0/22",
            "162.159.196.0/22",
            "162.159.200.0/22",
            "162.159.204.0/22"
        ).joinToString(",")

        val policy = WarpRangePolicy.parse(input)

        assertNotNull(policy)
        assertEquals(4096L, policy!!.totalIps)
    }

    @Test
    fun rejectsMoreThan4096Addresses() {
        val input = listOf(
            "162.159.192.0/22",
            "162.159.196.0/22",
            "162.159.200.0/22",
            "162.159.204.0/22",
            "162.159.208.0/32"
        ).joinToString(",")

        assertNull(WarpRangePolicy.parse(input))
    }

    @Test
    fun acceptsCommaNewlineAndWhitespaceSeparators() {
        val policy = WarpRangePolicy.parse(
            "162.159.198.1,\n188.114.96.1  162.159.199.1"
        )

        assertNotNull(policy)
        assertEquals(3L, policy!!.totalIps)
    }

    @Test
    fun sampleCandidatesNeverExceeds64() {
        val policy = WarpRangePolicy.parse(
            "162.159.192.0/22"
        )!!

        val candidates = policy.sampleCandidates(100)

        assertEquals(64, candidates.size)
        assertEquals(64, candidates.distinct().size)
    }

    @Test
    fun samplingIsDeterministic() {
        val policy = WarpRangePolicy.parse(
            "162.159.192.0/22"
        )!!

        assertEquals(
            policy.sampleCandidates(),
            policy.sampleCandidates()
        )
    }

    @Test
    fun samplingRespectsConfiguredPorts() {
        val policy = WarpRangePolicy.parse(
            "162.159.198.1:4500"
        )!!

        assertEquals(
            listOf("162.159.198.1:4500"),
            policy.sampleCandidates()
        )
    }

    @Test
    fun emptyAndWhitespaceRangesAreNotPolicies() {
        assertNull(WarpRangePolicy.parse(""))
        assertNull(WarpRangePolicy.parse("   \n "))
    }
}
