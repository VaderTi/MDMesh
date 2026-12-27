/*
 * MDMesh: fork of Headwind MDM. Apache-2.0.
 */
package com.hmdm.persistence;

/** Two installed applications would send opposite states for one Android package and permission. */
public class AppPermissionConflictException extends RuntimeException {
    public AppPermissionConflictException() {
        super("error.configuration.appPermissionConflict");
    }
}
