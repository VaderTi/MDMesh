package com.hmdm.rest.resource;

import com.hmdm.persistence.domain.Application;
import com.hmdm.persistence.domain.Configuration;
import com.hmdm.util.DesiredConfigBuilder;
import com.hmdm.testsupport.Fakes;
import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.assertEquals;

public class ConfigurationResourceAppActionsTest {

    @Test
    public void conflictingInstallAndUninstallActionsAreRejected() {
        Configuration configuration = new Configuration();
        configuration.setApplications(Arrays.asList(app("org.example.app", DesiredConfigBuilder.ACTION_INSTALL),
                app(" org.example.app ", DesiredConfigBuilder.ACTION_UNINSTALL)));

        assertEquals("A package cannot be assigned to both Install and Uninstall: [org.example.app]",
                Fakes.badRequestMessage(() -> ConfigurationResource.validateApplicationActions(configuration)));
    }

    @Test
    public void differentPackagesAndEmptyPackageNamesAreAllowed() {
        Configuration configuration = new Configuration();
        configuration.setApplications(Arrays.asList(app("org.example.installed", DesiredConfigBuilder.ACTION_INSTALL),
                app("org.example.removed", DesiredConfigBuilder.ACTION_UNINSTALL),
                app(" ", DesiredConfigBuilder.ACTION_INSTALL)));

        ConfigurationResource.validateApplicationActions(configuration);
    }

    @Test
    public void applicationLinkCannotAddUninstallBesideAnotherInstallOfSamePackage() {
        Application other = app("org.example.app", DesiredConfigBuilder.ACTION_INSTALL);
        other.setId(8);

        assertEquals("A package cannot be assigned to both Install and Uninstall: org.example.app",
                Fakes.badRequestMessage(() -> ApplicationResource.validateUninstallAgainstAssignments(
                        "org.example.app", 9, Arrays.asList(other))));
    }

    @Test
    public void applicationLinkCanChangeItsOwnPackageFromInstallToUninstall() {
        Application current = app("org.example.app", DesiredConfigBuilder.ACTION_INSTALL);
        current.setId(9);

        ApplicationResource.validateUninstallAgainstAssignments("org.example.app", 9, Arrays.asList(current));
    }

    private static Application app(String pkg, int action) {
        Application app = new Application();
        app.setPkg(pkg);
        app.setAction(action);
        return app;
    }
}
