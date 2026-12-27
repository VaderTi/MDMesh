/*
 * MDMesh: fork of Headwind MDM. Apache-2.0.
 */
package com.hmdm.persistence;

import com.hmdm.persistence.mapper.WireGuardMapper;
import com.hmdm.testsupport.PgDatabase;
import org.junit.ClassRule;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class WireGuardTargetsPgTest {
    @ClassRule
    public static final PgDatabase DB = new PgDatabase("wg_targets_");

    @Test
    public void reviewUsesTheCurrentDeviceNameAndKeepsTheFleetCustomerScoped() throws Exception {
        int customer = DB.customer();
        int configuration = DB.configuration(customer, "warehouse");
        DB.sql("INSERT INTO devices (number, customerId, configurationId, description, lastUpdate) VALUES "
                        + "('WH-1', " + customer + ", " + configuration + ", 'Front desk', 0)",
                "INSERT INTO wg_profiles (id, customerId, name, endpoints, addresses, ciphertext) VALUES "
                        + "('p1', " + customer + ", 'Office', '', '', 'fixture')",
                "INSERT INTO wg_assignments (id, profileId, deviceNumber, name, endpoints, addresses) "
                        + "VALUES ('t1', 'p1', 'WH-1', 'Office', '', '')");
        WireGuardMapper mapper = DB.get(WireGuardMapper.class);
        assertEquals("Front desk", mapper.fleet(customer).get(0).getDeviceDescription());
        assertTrue(mapper.fleet(DB.customer()).isEmpty());
        DB.sql("UPDATE devices SET description='Dispatch' WHERE number='WH-1'");
        assertEquals("Dispatch", mapper.assignments("WH-1").get(0).getDeviceDescription());
    }
}
