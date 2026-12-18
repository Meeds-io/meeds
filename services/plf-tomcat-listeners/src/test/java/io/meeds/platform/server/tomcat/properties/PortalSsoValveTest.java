/*
 * This file is part of the Meeds project (https://meeds.io/).
 * Copyright (C) 2020 - 2026 Meeds Association
 * contact@meeds.io
 * This program is free software; you can redistribute it and/or
 * modify it under the terms of the GNU Lesser General Public
 * License as published by the Free Software Foundation; either
 * version 3 of the License, or (at your option) any later version.
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU
 * Lesser General Public License for more details.
 * You should have received a copy of the GNU Lesser General Public License
 * along with this program; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin Street, Fifth Floor, Boston, MA  02110-1301, USA.
 */
package io.meeds.platform.server.tomcat.properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

import org.apache.catalina.Container;
import org.apache.catalina.LifecycleException;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.core.StandardEngine;
import org.apache.catalina.core.StandardHost;
import org.apache.catalina.core.StandardServer;
import org.apache.catalina.core.StandardService;
import org.apache.catalina.startup.HostConfig;
import org.apache.catalina.valves.ValveBase;
import org.gatein.sso.integration.SSODelegateValve;
import org.gatein.sso.integration.SSOUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import jakarta.servlet.ServletException;

/**
 * Deploys a portal in a Tomcat that holds the listener, without any kernel, as
 * for a portal deployed before the kernel reads <code>exo.properties</code>.
 * <p>
 * <code>portal-context.xml</code> is the <code>META-INF/context.xml</code> of
 * the portal web application of the portal repository: its SSO valve is the
 * real one, of <code>sso-agent</code>.
 */
class PortalSsoValveTest {

  @TempDir
  Path                    dir;

  private Properties      previous;

  private StandardServer  server;

  @BeforeEach
  void setUp() {
    previous = (Properties) System.getProperties().clone();
    // Tomcat would look for web fragments in every jar of the test
    System.setProperty("tomcat.util.scan.StandardJarScanFilter.jarsToSkip", "*.jar");
    RecordingValve.CONFIG_FILES.clear();
  }

  @AfterEach
  void tearDown() throws LifecycleException {
    if (server != null) {
      server.stop();
      server.destroy();
    }
    System.setProperties(previous);
  }

  @Test
  void theSsoValveGetsThePropertiesOfTheReadme() throws Exception {
    Path conf = Files.createDirectories(dir.resolve("gatein/conf"));
    // The valve class of the SAML add-on is replaced: it would need PicketLink and a keystore
    Files.writeString(conf.resolve("exo.properties"),
                      EarlyPropertiesListenerTest.README + "gatein.sso.valve.class=" + RecordingValve.class.getName() + "\n");
    System.setProperty(EarlyPropertiesListener.CONF_DIR_PROPERTY, conf.toString());

    Container portal = deployPortal();

    assertNotNull(portal);
    assertTrue(Arrays.stream(portal.getPipeline().getValves()).anyMatch(SSODelegateValve.class::isInstance));
    // The valve is enabled, and its class and its configuration file are resolved
    assertEquals(List.of(conf + "/saml2/picketlink-sp.xml"), RecordingValve.CONFIG_FILES);
    // Read once, when the valve is created: the SSO filters of the portal rely on it
    assertTrue(SSOUtils.isSSOEnabled());
  }

  private Container deployPortal() throws IOException, LifecycleException {
    Path metaInf = Files.createDirectories(dir.resolve("webapps/portal/META-INF"));
    try (InputStream context = getClass().getResourceAsStream("/portal-context.xml")) {
      Files.copy(context, metaInf.resolve("context.xml"));
    }

    StandardHost host = new StandardHost();
    host.setName("localhost");
    host.setAppBase("webapps");
    host.addLifecycleListener(new HostConfig());
    StandardEngine engine = new StandardEngine();
    engine.setName("Catalina");
    engine.setDefaultHost(host.getName());
    engine.addChild(host);
    StandardService service = new StandardService();
    service.setName("Catalina");
    service.setContainer(engine);
    server = new StandardServer();
    server.setPort(-1);
    server.setCatalinaHome(dir.toFile());
    server.setCatalinaBase(dir.toFile());
    server.addService(service);
    server.addLifecycleListener(new EarlyPropertiesListener());
    server.start();
    return host.findChild("/portal");
  }

  /** Stands for the SAML valve: records the configuration file it is given. */
  public static class RecordingValve extends ValveBase {

    static final List<String> CONFIG_FILES = new ArrayList<>();

    public void setConfigFile(String configFile) {
      CONFIG_FILES.add(configFile);
    }

    @Override
    public void invoke(Request request, Response response) throws IOException, ServletException {
      getNext().invoke(request, response);
    }
  }
}
