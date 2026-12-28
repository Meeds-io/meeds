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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.apache.catalina.Lifecycle;
import org.apache.catalina.LifecycleEvent;
import org.apache.catalina.LifecycleException;
import org.apache.catalina.core.StandardServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.exoplatform.container.util.ContainerUtil;

class EarlyPropertiesListenerTest {

  /** The properties the README of the SAML2 add-on asks to add to exo.properties. */
  static final String             README = """
      gatein.sso.enabled=true
      gatein.sso.saml.sp.enabled=true
      gatein.sso.callback.enabled=true
      gatein.sso.valve.enabled=true
      gatein.sso.valve.class=org.gatein.sso.saml.plugin.valve.ServiceProviderAuthenticator
      gatein.sso.filter.login.sso.url=/portal/dologin
      gatein.sso.filter.initiatelogin.enabled=false
      gatein.sso.filter.logout.enabled=true
      gatein.sso.filter.logout.class=org.gatein.sso.saml.plugin.filter.SAML2LogoutFilter
      gatein.sso.filter.logout.url=${gatein.sso.sp.url}?GLO=true

      # Custom properties

      gatein.sso.sp.host=SP_HOSTNAME
      gatein.sso.sp.url=${gatein.sso.sp.host}/portal/dologin
      gatein.sso.idp.host=IDP_HOSTNAME
      gatein.sso.idp.url=IDP_SAML_ENDPOINT
      gatein.sso.idp.url.logout=IDP_SAML_ENDPOINT_LOGOUT
      gatein.sso.idp.alias=IDP_SIGNING_ALIAS
      gatein.sso.sp.alias=SP_SIGNING_ALIAS
      gatein.sso.sp.signingkeypass=SP_SIGNING_KEY_PASS
      gatein.sso.picketlink.keystorepass=SP_KEYSTORE_PASS
      gatein.sso.picketlink.keystore=${exo.conf.dir}/saml2/jbid_test_keystore.jks
      """;

  @TempDir
  Path                          dir;

  private Properties            system;

  private EarlyPropertiesListener listener;

  @BeforeEach
  void setUp() {
    system = new Properties();
    system.setProperty(EarlyPropertiesListener.CONF_DIR_PROPERTY, dir.toString());
    listener = new EarlyPropertiesListener();
  }

  private void write(String content) throws IOException {
    Files.writeString(dir.resolve("exo.properties"), content, StandardCharsets.ISO_8859_1);
  }

  /**
   * Reads the files with the parser of the kernel, for the root container then
   * for the portal container: the file of exo.properties.url as it is
   * (PropertyConfigurator), then docker.properties and exo.properties, their
   * secret files read and an unreadable one ignored (ExtendedPropertyConfigurator).
   */
  private Properties kernelProperties(Path url) throws IOException {
    Properties previous = (Properties) System.getProperties().clone();
    Properties kernel = new Properties();
    try {
      for (int pass = 0; pass < 2; pass++) {
        if (url != null) {
          load(url, false, kernel);
        }
        load(dir.resolve("docker.properties"), true, kernel);
        load(dir.resolve("exo.properties"), true, kernel);
      }
    } finally {
      System.setProperties(previous);
    }
    return kernel;
  }

  private static void load(Path file, boolean secrets, Properties kernel) throws IOException {
    Map<String, String> properties = ContainerUtil.loadProperties(file.toUri().toURL());
    for (Map.Entry<String, String> entry : properties.entrySet()) {
      String value = entry.getValue();
      if (secrets && value.startsWith(EarlyPropertiesListener.SECRET_FILE_PREFIX)) {
        Path secret = Path.of(value.substring(EarlyPropertiesListener.SECRET_FILE_PREFIX.length()).trim());
        value = Files.isReadable(secret) ? new String(Files.readAllBytes(secret), StandardCharsets.UTF_8).replaceAll("[\\r\\n]+$", "") : null;
      }
      if (value != null) {
        System.setProperty(entry.getKey(), value);
        kernel.setProperty(entry.getKey(), value);
      }
    }
  }

  /** Runs an action with the given system properties. */
  private static void withSystemProperties(Properties properties, Runnable action) {
    Properties previous = System.getProperties();
    System.setProperties(properties);
    try {
      action.run();
    } finally {
      System.setProperties(previous);
    }
  }

  private static List<String> logsOf(Runnable action) {
    List<String> logged = new ArrayList<>();
    Handler handler = new Handler() {
      @Override
      public void publish(LogRecord entry) {
        logged.add(entry.getLevel() + " " + entry.getMessage());
      }

      @Override
      public void flush() {
        // nothing to flush
      }

      @Override
      public void close() {
        // nothing to close
      }
    };
    Logger logger = Logger.getLogger(EarlyPropertiesListener.class.getName());
    logger.addHandler(handler);
    try {
      action.run();
    } finally {
      logger.removeHandler(handler);
    }
    return logged;
  }

  @Test
  void ssoPropertiesAreSetAndOthersAreNot() throws IOException {
    write("gatein.sso.valve.class=a.B\nexo.other=x\n" + EarlyPropertiesListener.SECRET_FILE_STRICT_PROPERTY + "=true\n");

    List<String> applied = listener.apply(system);

    assertEquals(List.of("gatein.sso.valve.class"), applied);
    assertEquals("a.B", system.getProperty("gatein.sso.valve.class"));
    assertNull(system.getProperty("exo.other"));
    assertNull(system.getProperty(EarlyPropertiesListener.SECRET_FILE_STRICT_PROPERTY));
  }

  @Test
  void aSystemPropertyAlreadySetWins() throws IOException {
    write("gatein.sso.idp.alias=fromFile\n");
    system.setProperty("gatein.sso.idp.alias", "fromJvmOption");

    assertTrue(listener.apply(system).isEmpty());

    assertEquals("fromJvmOption", system.getProperty("gatein.sso.idp.alias"));
  }

  @Test
  void referencesAreResolvedFromTheJvmThenFromTheFile() throws IOException {
    write("""
        gatein.sso.sp.host=https://sp
        gatein.sso.sp.url=${gatein.sso.sp.host}/portal/dologin
        gatein.sso.filter.logout.url=${gatein.sso.sp.url}?GLO=true
        gatein.sso.idp.url=${idp.base}/login
        gatein.sso.nameid=${missing.one:urn:persistent}
        gatein.sso.keystore=${missing.dir::/x}/ks.jks
        gatein.sso.escaped=${missing:a\\\\{b\\\\}}
        gatein.sso.empty=${}
        """);
    system.setProperty("idp.base", "https://idp");

    listener.apply(system);

    assertEquals("https://sp/portal/dologin", system.getProperty("gatein.sso.sp.url"));
    assertEquals("https://sp/portal/dologin?GLO=true", system.getProperty("gatein.sso.filter.logout.url"));
    assertEquals("https://idp/login", system.getProperty("gatein.sso.idp.url"));
    assertEquals("urn:persistent", system.getProperty("gatein.sso.nameid"));
    assertEquals(":/x/ks.jks", system.getProperty("gatein.sso.keystore"));
    assertEquals("a{b}", system.getProperty("gatein.sso.escaped"));
    assertEquals("${}", system.getProperty("gatein.sso.empty"));
  }

  @Test
  void aPropertyWithAnUndefinedReferenceOrACycleIsNotSet() throws IOException {
    write("gatein.sso.a=${undefined}\ngatein.sso.b=${gatein.sso.c}\ngatein.sso.c=${gatein.sso.b}\n");

    assertTrue(listener.apply(system).isEmpty());

    assertNull(system.getProperty("gatein.sso.a"));
    assertNull(system.getProperty("gatein.sso.b"));
  }

  @Test
  void aSecretFileIsReadAndAnUnreadableOneIsSkipped() throws IOException {
    Path secret = dir.resolve("secret");
    Files.writeString(secret, "s3cr3t\n");
    write("gatein.sso.picketlink.keystorepass=secret-file:" + secret + "\n"
        + "gatein.sso.sp.signingkeypass=secret-file:" + dir.resolve("absent") + "\n");

    List<String> applied = listener.apply(system);

    assertEquals(List.of("gatein.sso.picketlink.keystorepass"), applied);
    assertEquals("s3cr3t", system.getProperty("gatein.sso.picketlink.keystorepass"));
    assertNull(system.getProperty("gatein.sso.sp.signingkeypass"));
  }

  @Test
  void aMissingFileOrDirectoryIsIgnored() {
    assertTrue(listener.apply(system).isEmpty());
    assertTrue(listener.apply(new Properties()).isEmpty());
  }

  @Test
  void theConfDirectoryMayBeQuotedLikeSetenvWritesIt() throws IOException {
    write("gatein.sso.a=1\n");
    system.setProperty(EarlyPropertiesListener.CONF_DIR_PROPERTY, "\"" + dir + "\"");

    assertEquals(List.of("gatein.sso.a"), listener.apply(system));
  }

  @Test
  void onlyTheFirstBeforeInitEventReadsTheFileIntoTheJvm() throws IOException {
    write("gatein.sso.early.test.value=1\n");
    String previous = System.getProperty(EarlyPropertiesListener.CONF_DIR_PROPERTY);
    System.setProperty(EarlyPropertiesListener.CONF_DIR_PROPERTY, dir.toString());
    try {
      listener.lifecycleEvent(new LifecycleEvent(new StandardServer(), Lifecycle.START_EVENT, null));
      assertNull(System.getProperty("gatein.sso.early.test.value"));

      listener.lifecycleEvent(new LifecycleEvent(new StandardServer(), Lifecycle.BEFORE_INIT_EVENT, null));
      assertEquals("1", System.getProperty("gatein.sso.early.test.value"));

      System.clearProperty("gatein.sso.early.test.value");
      listener.lifecycleEvent(new LifecycleEvent(new StandardServer(), Lifecycle.BEFORE_INIT_EVENT, null));
      assertNull(System.getProperty("gatein.sso.early.test.value"));
    } finally {
      System.clearProperty("gatein.sso.early.test.value");
      if (previous == null) {
        System.clearProperty(EarlyPropertiesListener.CONF_DIR_PROPERTY);
      } else {
        System.setProperty(EarlyPropertiesListener.CONF_DIR_PROPERTY, previous);
      }
    }
  }

  @Test
  void dockerPropertiesAreReadFirstAndExoPropertiesWin() throws IOException {
    Files.writeString(dir.resolve("docker.properties"), "gatein.sso.a=docker\ngatein.sso.b=docker\n");
    write("gatein.sso.a=exo\n");

    listener.apply(system);

    assertEquals("exo", system.getProperty("gatein.sso.a"));
    assertEquals("docker", system.getProperty("gatein.sso.b"));
  }

  @Test
  void aSecretReferencedFromAnotherFileInsideALongerValueIsResolved() throws IOException {
    Path secret = dir.resolve("secret");
    Files.writeString(secret, "s3cr3t\n");
    Files.writeString(dir.resolve("docker.properties"), "gatein.sso.z.pass=secret-file:" + secret + "\n");
    write("gatein.sso.a.url=user:${gatein.sso.z.pass}@host\n");

    listener.apply(system);

    assertEquals("user:s3cr3t@host", system.getProperty("gatein.sso.a.url"));
  }

  @Test
  void anUnreadableSecretFailsTheStartInStrictMode() throws IOException {
    write("gatein.sso.pass=secret-file:" + dir.resolve("absent") + "\n");
    system.setProperty(EarlyPropertiesListener.SECRET_FILE_STRICT_PROPERTY, "true");

    assertThrows(SecretFileException.class, () -> listener.apply(system));
    assertNull(system.getProperty("gatein.sso.pass"));
  }

  @Test
  void theStrictModeOfDockerPropertiesAppliesToTheSecretsOfExoPropertiesAndWinsOverAJvmOption() throws IOException {
    write("gatein.sso.pass=secret-file:" + dir.resolve("absent") + "\n");
    Path docker = dir.resolve("docker.properties");

    Files.writeString(docker, EarlyPropertiesListener.SECRET_FILE_STRICT_PROPERTY + "=true\n");
    assertThrows(SecretFileException.class, () -> listener.apply(system));

    Files.writeString(docker, EarlyPropertiesListener.SECRET_FILE_STRICT_PROPERTY + "=false\n");
    system.setProperty(EarlyPropertiesListener.SECRET_FILE_STRICT_PROPERTY, "true");
    assertTrue(listener.apply(system).isEmpty());
  }

  @Test
  void aReferenceOfTheStrictModeGetsItsDefault() throws IOException {
    write("gatein.sso.pass=secret-file:" + dir.resolve("absent") + "\n");
    Path docker = dir.resolve("docker.properties");
    String strict = EarlyPropertiesListener.SECRET_FILE_STRICT_PROPERTY;

    Files.writeString(docker, strict + "=${SECRETS_STRICT:true}\n");
    assertThrows(SecretFileException.class, () -> listener.apply(system));

    Files.writeString(docker, strict + "=${SECRETS_STRICT:false}\n");
    assertTrue(listener.apply(system).isEmpty());
  }

  @Test
  void aReferenceOfTheStrictModeGetsTheSetVariable() throws IOException {
    write("gatein.sso.pass=secret-file:" + dir.resolve("absent") + "\n");
    Path docker = dir.resolve("docker.properties");
    String strict = EarlyPropertiesListener.SECRET_FILE_STRICT_PROPERTY;

    system.setProperty("SECRETS_STRICT", "false");
    Files.writeString(docker, strict + "=${SECRETS_STRICT:true}\n");
    assertTrue(listener.apply(system).isEmpty());

    system.setProperty("SECRETS_STRICT", "true");
    Files.writeString(docker, strict + "=${SECRETS_STRICT}\n");
    assertThrows(SecretFileException.class, () -> listener.apply(system));

    Files.writeString(docker, "strict.mode=true\n" + strict + "=${strict.mode}\n");
    system.remove("SECRETS_STRICT");
    assertThrows(SecretFileException.class, () -> listener.apply(system));
  }

  @Test
  void aPlainStrictModeIsReadAsItIsWritten() throws IOException {
    write("gatein.sso.pass=secret-file:" + dir.resolve("absent") + "\n");
    Path docker = dir.resolve("docker.properties");
    String strict = EarlyPropertiesListener.SECRET_FILE_STRICT_PROPERTY;

    Files.writeString(docker, strict + "=true\n");
    assertThrows(SecretFileException.class, () -> listener.apply(system));

    Files.writeString(docker, strict + "=false\n");
    assertTrue(listener.apply(system).isEmpty());
  }

  @Test
  void aReferenceOfTheStrictModeToALineBelowCounts() throws IOException {
    write("gatein.sso.pass=secret-file:" + dir.resolve("absent") + "\n");
    Files.writeString(dir.resolve("docker.properties"),
                      EarlyPropertiesListener.SECRET_FILE_STRICT_PROPERTY + "=${strict.mode}\nstrict.mode=true\n");

    assertThrows(SecretFileException.class, () -> listener.apply(system));
  }

  @Test
  void aReferenceOfTheStrictModeOfTheFileOfExoPropertiesUrlIsResolved() throws IOException {
    Path url = dir.resolve("url.properties");
    Files.writeString(url, EarlyPropertiesListener.SECRET_FILE_STRICT_PROPERTY + "=${SECRETS_STRICT:true}\n");
    Files.writeString(dir.resolve("docker.properties"), "gatein.sso.pass=secret-file:" + dir.resolve("absent") + "\n");
    system.setProperty(EarlyPropertiesListener.PROPERTIES_URL_PROPERTY, "file:" + url);

    assertThrows(SecretFileException.class, () -> listener.apply(system));
  }

  @Test
  void theStrictModeOfAFileDoesNotApplyToItsOwnSecrets() throws IOException {
    String content = EarlyPropertiesListener.SECRET_FILE_STRICT_PROPERTY + "=true\n"
        + "gatein.sso.pass=secret-file:" + dir.resolve("absent") + "\n";

    // The kernel fails the portal container only, the server starts
    write(content);
    assertTrue(listener.apply(system).isEmpty());

    write("");
    Files.writeString(dir.resolve("docker.properties"), content);
    assertTrue(listener.apply(system).isEmpty());
  }

  @Test
  void thePathOfASecretFileCanHoldReferences() throws IOException {
    Files.createDirectory(dir.resolve("secrets"));
    Files.writeString(dir.resolve("secrets/pass"), "s3cr3t\n");
    Files.writeString(dir.resolve("docker.properties"), "gatein.sso.url=user:${gatein.sso.pass}@host\n");
    write("gatein.sso.pass=secret-file:${exo.conf.dir}/secrets/pass\n");
    system.setProperty(EarlyPropertiesListener.SECRET_FILE_STRICT_PROPERTY, "true");

    listener.apply(system);

    assertEquals("s3cr3t", system.getProperty("gatein.sso.pass"));
    assertEquals("user:s3cr3t@host", system.getProperty("gatein.sso.url"));
  }

  @Test
  void theSecretThatCannotBeReadIsNamed() throws IOException {
    write("gatein.sso.url=user:${other.pass}@host\nother.pass=secret-file:" + dir.resolve("absent") + "\n");

    List<String> logged = logsOf(() -> listener.apply(system));

    assertEquals(List.of("WARNING The secret file of property other.pass cannot be read (NoSuchFileException)",
                         "WARNING Property gatein.sso.url not exposed early: it cannot be resolved"),
                 logged);
  }

  @Test
  void referencesAreResolvedLikeTheKernelDoes() throws IOException {
    write("""
        gatein.sso.host=https://sp
        gatein.sso.reference=${gatein.sso.host}/portal/dologin
        gatein.sso.several=${gatein.sso.host}-${gatein.sso.host}
        gatein.sso.default=${missing:urn:persistent}
        gatein.sso.default.empty=a${missing:}b
        gatein.sso.default.unused=${gatein.sso.host:unused}
        gatein.sso.default.escaped=${missing:a\\\\{b\\\\}}
        gatein.sso.default.nested=${missing:${gatein.sso.host\\\\}/x}
        gatein.sso.default.nested.unescaped=${missing:${gatein.sso.host}/x}
        gatein.sso.backslash=${missing:x\\\\\\\\}y
        gatein.sso.backslash.before=\\\\${gatein.sso.host}
        gatein.sso.backslash.inside=$\\\\{gatein.sso.host}
        gatein.sso.dollars=$${gatein.sso.host}$
        gatein.sso.empty=${}${gatein.sso.host}
        gatein.sso.unterminated=${gatein.sso.host}${gatein
        gatein.sso.latin1=caf\u00e9 \\u00e9
        gatein.sso.spaces=${gatein.sso.host}?GLO=true\s
        """);

    listener.apply(system);

    Map<String, String> kernel = ContainerUtil.loadProperties(dir.resolve("exo.properties").toUri().toURL());
    assertEquals(17, kernel.size());
    kernel.forEach((name, value) -> assertEquals(value, system.getProperty(name), name));
  }

  @Test
  void theFilesAreResolvedOneAfterTheOtherLikeTheKernelDoes() throws IOException {
    Files.writeString(dir.resolve("docker.properties"), """
        gatein.sso.host=A
        gatein.sso.docker.url=${gatein.sso.host}/x
        gatein.sso.docker.below=${gatein.sso.below}/x
        gatein.sso.docker.default=${gatein.sso.below:unset}/x
        gatein.sso.below=A
        gatein.sso.docker.other=${gatein.sso.exo.only}/x
        gatein.sso.docker.only=A
        gatein.sso.extended=A
        gatein.sso.twice=A
        gatein.sso.docker.twice=${gatein.sso.twice}/x
        gatein.sso.twice=B
        """);
    write("""
        gatein.sso.exo.above=${gatein.sso.host}/y
        gatein.sso.host=B
        gatein.sso.exo.url=${gatein.sso.host}/y
        gatein.sso.below=B
        gatein.sso.exo.only=B
        gatein.sso.exo.other=${gatein.sso.docker.only}/${gatein.sso.docker.url}/y
        gatein.sso.extended=${gatein.sso.extended}/y
        gatein.sso.exo.forward=${gatein.sso.exo.last}/y
        gatein.sso.exo.last=B
        gatein.sso.twice=C
        """);

    listener.apply(system);

    assertEquals("A/x", system.getProperty("gatein.sso.docker.url"));
    assertEquals("B/y", system.getProperty("gatein.sso.exo.url"));
    assertEquals("A/y", system.getProperty("gatein.sso.extended"));
    Properties kernel = kernelProperties(null);
    assertEquals(16, kernel.size());
    kernel.forEach((name, value) -> assertEquals(value, system.getProperty((String) name), (String) name));
  }

  @Test
  void aJvmOptionAlsoAppliesToTheValuesThatReferenceIt() throws IOException {
    write("gatein.sso.host=file\ngatein.sso.url=${gatein.sso.host}/x\n");
    system.setProperty("gatein.sso.host", "jvm");

    assertEquals(List.of("gatein.sso.url"), listener.apply(system));

    assertEquals("jvm/x", system.getProperty("gatein.sso.url"));
  }

  @Test
  void anUnreadableSecretLeavesTheValueOfThePreviousFile() throws IOException {
    Files.writeString(dir.resolve("docker.properties"), "gatein.sso.a=docker\ngatein.sso.b=docker\n");
    write("gatein.sso.a=secret-file:" + dir.resolve("absent") + "\ngatein.sso.b=${undefined}\n");

    assertEquals(List.of("gatein.sso.a"), listener.apply(system));

    assertEquals("docker", system.getProperty("gatein.sso.a"));
  }

  @Test
  void aReferenceToAnUnreadableSecretGetsTheValueOfTheNextFileLikeInTheKernel() throws IOException {
    String absent = "secret-file:" + dir.resolve("absent");
    Files.writeString(dir.resolve("docker.properties"), """
        gatein.sso.x=${gatein.sso.a}/x
        gatein.sso.a=docker
        gatein.sso.b=%s
        """.formatted(absent));
    write("""
        gatein.sso.a=%s
        gatein.sso.y=${gatein.sso.b:unset}/y
        gatein.sso.b=exo
        """.formatted(absent));

    listener.apply(system);

    assertEquals("docker/x", system.getProperty("gatein.sso.x"));
    assertEquals("exo/y", system.getProperty("gatein.sso.y"));
    Properties kernel = kernelProperties(null);
    assertEquals(4, kernel.size());
    kernel.forEach((name, value) -> assertEquals(value, system.getProperty((String) name), (String) name));
  }

  @Test
  void aPropertySetTwiceIsNamedButNotASecret() throws IOException {
    Path secret = dir.resolve("secret");
    Files.writeString(secret, "s3cr3t");
    write("gatein.sso.a=file\ngatein.sso.b=same\ngatein.sso.c=secret-file:" + secret + "\n");
    system.setProperty("gatein.sso.a", "jvm");
    system.setProperty("gatein.sso.b", "same");
    system.setProperty("gatein.sso.c", "jvm");

    List<String> logged = logsOf(() -> assertTrue(listener.apply(system).isEmpty()));

    assertEquals(List.of("WARNING Property gatein.sso.a is set by a system property and, with another value, in the "
        + "properties files: the system property applies until the kernel reads the files, then their value replaces it. "
        + "Set it in one place only"), logged);
  }

  @Test
  void theSamlConfigurationFileGetsItsDefaultWithThePropertiesOfTheReadme() throws IOException {
    write(README);

    List<String> applied = listener.apply(system);

    assertEquals(dir + "/saml2/picketlink-sp.xml", system.getProperty("gatein.sso.saml.config.file"));
    assertTrue(applied.contains("gatein.sso.saml.config.file"), applied.toString());
  }

  @Test
  void theKeystoreGetsItsDefault() throws IOException {
    write("gatein.sso.valve.enabled=true\ngatein.sso.saml.config.file=/etc/sp.xml\n");

    assertEquals(List.of("gatein.sso.saml.config.file", "gatein.sso.valve.enabled", "gatein.sso.picketlink.keystore"),
                 listener.apply(system));

    assertEquals("/etc/sp.xml", system.getProperty("gatein.sso.saml.config.file"));
    assertEquals(dir + "/saml2/jbid_test_keystore.jks", system.getProperty("gatein.sso.picketlink.keystore"));
  }

  @Test
  void theKeystoreOfTheFilesOrOfAJvmOptionWins() throws IOException {
    write("gatein.sso.valve.enabled=true\ngatein.sso.picketlink.keystore=/etc/sp.jks\n");
    listener.apply(system);
    assertEquals("/etc/sp.jks", system.getProperty("gatein.sso.picketlink.keystore"));

    write("gatein.sso.valve.enabled=true\n");
    system.setProperty("gatein.sso.picketlink.keystore", "/opt/sp.jks");
    listener.apply(system);
    assertEquals("/opt/sp.jks", system.getProperty("gatein.sso.picketlink.keystore"));
  }

  @Test
  void theDefaultOfTheSamlConfigurationFileIsTheOneOfAQuotedConfDirectory() throws IOException {
    write(README);
    system.setProperty(EarlyPropertiesListener.CONF_DIR_PROPERTY, "\"" + dir + "\"");

    listener.apply(system);

    assertEquals(dir + "/saml2/picketlink-sp.xml", system.getProperty("gatein.sso.saml.config.file"));
  }

  @Test
  void theSamlConfigurationFileOfTheFilesWins() throws IOException {
    write(README + "gatein.sso.saml.config.file=/etc/sp.xml\n");

    listener.apply(system);

    assertEquals("/etc/sp.xml", system.getProperty("gatein.sso.saml.config.file"));
  }

  @Test
  void aSamlConfigurationFileThatCannotBeResolvedIsNotReplacedByTheDefault() throws IOException {
    write(README + "gatein.sso.saml.config.file=${undefined}/sp.xml\n");

    listener.apply(system);

    assertNull(system.getProperty("gatein.sso.saml.config.file"));
  }

  @Test
  void theSamlConfigurationFileOfAJvmOptionWins() throws IOException {
    write(README);
    system.setProperty("gatein.sso.saml.config.file", "/opt/sp.xml");

    assertFalse(listener.apply(system).contains("gatein.sso.saml.config.file"));

    assertEquals("/opt/sp.xml", system.getProperty("gatein.sso.saml.config.file"));
  }

  @Test
  void theSamlConfigurationFileHasNoDefaultWhenTheValveIsOff() throws IOException {
    write("gatein.sso.enabled=true\n");
    assertEquals(List.of("gatein.sso.enabled"), listener.apply(system));

    write("gatein.sso.valve.enabled=false\n");
    assertEquals(List.of("gatein.sso.valve.enabled"), listener.apply(system));
  }

  @Test
  void theSamlConfigurationFileHasNoDefaultWhenAJvmOptionTurnsTheValveOff() throws IOException {
    write(README);
    system.setProperty("gatein.sso.valve.enabled", "false");

    listener.apply(system);

    assertNull(system.getProperty("gatein.sso.saml.config.file"));
  }

  @Test
  void theSamlConfigurationFileGetsItsDefaultWhenOnlyAJvmOptionEnablesTheValve() {
    system.setProperty("gatein.sso.valve.enabled", "true");

    assertEquals(List.of("gatein.sso.picketlink.keystore", "gatein.sso.saml.config.file"), listener.apply(system));

    assertEquals(dir + "/saml2/picketlink-sp.xml", system.getProperty("gatein.sso.saml.config.file"));
    assertEquals(dir + "/saml2/jbid_test_keystore.jks", system.getProperty("gatein.sso.picketlink.keystore"));
  }

  @Test
  void theSamlConfigurationFileHasNoDefaultWithoutAConfDirectory() {
    system.setProperty("gatein.sso.valve.enabled", "true");
    system.remove(EarlyPropertiesListener.CONF_DIR_PROPERTY);
    assertTrue(listener.apply(system).isEmpty());
    assertNull(system.getProperty("gatein.sso.saml.config.file"));

    system.setProperty(EarlyPropertiesListener.CONF_DIR_PROPERTY, " ");
    assertTrue(listener.apply(system).isEmpty());
    assertNull(system.getProperty("gatein.sso.saml.config.file"));
  }

  @Test
  void theValuesAreNotLogged() throws IOException {
    Path secret = dir.resolve("secret");
    Files.writeString(secret, "SENSITIVE");
    write(README + "gatein.sso.a=SENSITIVE\ngatein.sso.b=secret-file:" + secret + "\ngatein.sso.c=SENSITIVE${missing}\n"
        + "gatein.sso.d=SENSITIVE\n");
    system.setProperty("gatein.sso.d", "jvm");

    List<String> logged = logsOf(() -> listener.apply(system));

    assertEquals(4, logged.size(), logged.toString());
    assertTrue(logged.stream().noneMatch(line -> line.contains("SENSITIVE")), logged.toString());
  }

  @Test
  void aJvmOptionDifferingFromTheFileIsKept() throws IOException {
    write("gatein.sso.a=file\n");
    system.setProperty("gatein.sso.a", "jvm");

    assertTrue(listener.apply(system).isEmpty());
    assertEquals("jvm", system.getProperty("gatein.sso.a"));
  }

  @Test
  void aMalformedFileIsIgnoredAsAWhole() throws IOException {
    Files.writeString(dir.resolve("docker.properties"), "gatein.sso.b=docker\n");
    write("gatein.sso.a=1\ngatein.sso.b=exo\ngatein.sso.picketlink.keystore=C:\\users\\keystore.jks\n");

    assertEquals(List.of("gatein.sso.b"), listener.apply(system));

    assertEquals("docker", system.getProperty("gatein.sso.b"));
  }

  @Test
  void anUnterminatedReferenceIsKeptAsIs() throws IOException {
    write("gatein.sso.a=before ${unterminated\n");

    listener.apply(system);

    assertEquals("before ${unterminated", system.getProperty("gatein.sso.a"));
  }

  @Test
  void anEscapeIsAnOddNumberOfBackslashes() throws IOException {
    write("gatein.sso.a=${missing:x\\\\\\\\}y\ngatein.sso.b=${missing:x\\\\}y}\n");

    listener.apply(system);

    assertEquals("x\\\\y", system.getProperty("gatein.sso.a"));
    assertEquals("x}y", system.getProperty("gatein.sso.b"));
  }

  @Test
  void aSecretIsNotReadForAPropertyAlreadySet() throws IOException {
    write("gatein.sso.pass=secret-file:" + dir.resolve("absent") + "\n");
    system.setProperty("gatein.sso.pass", "jvm");
    system.setProperty(EarlyPropertiesListener.SECRET_FILE_STRICT_PROPERTY, "true");

    assertTrue(listener.apply(system).isEmpty());
    assertEquals("jvm", system.getProperty("gatein.sso.pass"));
  }

  @Test
  void aSecretReachedThroughAReferenceIsNotReadForAPropertyAlreadySet() throws IOException {
    Path secret = dir.resolve("secret");
    Files.writeString(secret, "s3cr3t");
    // other.b is not exposed itself: only the property already set could make the secret be read
    write("gatein.sso.a=${other.b}\nother.b=secret-file:" + secret + "\n");
    system.setProperty("gatein.sso.a", "jvm");

    List<String> logged = logsOf(() -> assertTrue(listener.apply(system).isEmpty()));

    // comparing the secret with the property already set would read it, and warn
    assertEquals(List.of(), logged);
    assertEquals("jvm", system.getProperty("gatein.sso.a"));

    // Nor is the value of another line taken in place of the secret that is not read, which would be reported as differing
    Files.writeString(dir.resolve("docker.properties"), "gatein.sso.a=${other.b}\nother.b=docker\n");
    write("other.b=secret-file:" + secret + "\n");
    assertEquals(List.of(), logsOf(() -> assertTrue(listener.apply(system).isEmpty())));
  }

  @Test
  void aStrictSecretFailsTheInitializationOfTomcat() throws IOException {
    write("gatein.sso.pass=secret-file:" + dir.resolve("absent") + "\n");
    Properties properties = (Properties) System.getProperties().clone();
    properties.setProperty(EarlyPropertiesListener.CONF_DIR_PROPERTY, dir.toString());
    properties.setProperty(EarlyPropertiesListener.SECRET_FILE_STRICT_PROPERTY, "true");
    StandardServer server = new StandardServer();
    server.addLifecycleListener(new EarlyPropertiesListener());

    withSystemProperties(properties, () -> {
      LifecycleException failure = assertThrows(LifecycleException.class, server::init);
      assertInstanceOf(SecretFileException.class, failure.getCause());
    });
  }

  @Test
  void anyOtherFailureIsLoggedAndTheServerStarts() {
    Properties properties = new Properties() {
      private static final long serialVersionUID = 1L;

      @Override
      public String getProperty(String key) {
        if (EarlyPropertiesListener.PROPERTIES_URL_PROPERTY.equals(key)) {
          throw new IllegalStateException("unexpected");
        }
        return super.getProperty(key);
      }
    };
    properties.putAll(System.getProperties());
    LifecycleEvent event = new LifecycleEvent(new StandardServer(), Lifecycle.BEFORE_INIT_EVENT, null);

    List<String> logged = logsOf(() -> withSystemProperties(properties, () -> listener.lifecycleEvent(event)));

    assertEquals(List.of("SEVERE Cannot expose the properties of exo.properties as system properties"), logged);
  }

  @Test
  void theStrictModeOfASecretReachedThroughAReferenceIsTheOneOfTheFileHoldingIt() throws IOException {
    String strict = EarlyPropertiesListener.SECRET_FILE_STRICT_PROPERTY;
    String absent = "secret-file:" + dir.resolve("absent");
    Path docker = dir.resolve("docker.properties");

    // Not strict for the secrets of docker.properties: the kernel ignores the secret, the reference stays unresolved
    Files.writeString(docker, strict + "=true\ngatein.sso.d=" + absent + "\n");
    write("gatein.sso.x=${gatein.sso.d}\n");
    List<String> logged = logsOf(() -> assertTrue(listener.apply(system).isEmpty()));
    assertTrue(logged.contains("WARNING Property gatein.sso.x not exposed early: it cannot be resolved"), logged.toString());

    // Strict for the secrets of docker.properties, not for the ones of exo.properties: the kernel fails
    Files.writeString(docker, strict + "=false\nother.d=" + absent + "\n");
    write("gatein.sso.x=${other.d}\n");
    system.setProperty(strict, "true");
    assertThrows(SecretFileException.class, () -> listener.apply(system));
  }

  @Test
  void aSecretIsReadLikeTheKernelWithoutLimitAndWithAnInvalidByteReplaced() throws IOException {
    Path secret = dir.resolve("secret");
    String large = "x".repeat(128 * 1024);
    Files.write(secret, new byte[] { 'a', (byte) 0xFF, 'b' });
    Files.writeString(secret, large + "\n", StandardOpenOption.APPEND);
    write("gatein.sso.pass=secret-file:" + secret + "\ngatein.sso.large=" + large + "\n");

    assertEquals(List.of("gatein.sso.large", "gatein.sso.pass"), listener.apply(system));

    assertEquals("a�b" + large, system.getProperty("gatein.sso.pass"));
  }

  @Test
  void theFileOfExoPropertiesUrlIsReadFirstAndAsItIsLikeInTheKernel() throws IOException {
    Path secret = dir.resolve("secret");
    Files.writeString(secret, "s3cr3t\n");
    Path url = dir.resolve("url.properties");
    Files.writeString(url, """
        gatein.sso.a=url
        gatein.sso.b=url
        gatein.sso.e=url
        gatein.sso.s=secret-file:%s
        gatein.sso.url.reference=${gatein.sso.docker.only}/u
        """.formatted(secret));
    Files.writeString(dir.resolve("docker.properties"), """
        gatein.sso.b=docker
        gatein.sso.c=${gatein.sso.a}/d
        gatein.sso.both=${gatein.sso.e}/d
        gatein.sso.docker.only=D
        gatein.sso.secret=secret-file:%s
        gatein.sso.secret.above=user:${gatein.sso.secret}@host
        """.formatted(secret));
    write("""
        gatein.sso.e=exo
        gatein.sso.secret.other=${gatein.sso.secret}
        gatein.sso.secret.url=${gatein.sso.s}
        """);
    system.setProperty(EarlyPropertiesListener.PROPERTIES_URL_PROPERTY, "file:" + url);

    listener.apply(system);

    assertEquals("url", system.getProperty("gatein.sso.a"));
    assertEquals("docker", system.getProperty("gatein.sso.b"));
    assertEquals("url/d", system.getProperty("gatein.sso.both"));
    assertEquals("secret-file:" + secret, system.getProperty("gatein.sso.s"));
    assertEquals("user:secret-file:" + secret + "@host", system.getProperty("gatein.sso.secret.above"));
    assertEquals("s3cr3t", system.getProperty("gatein.sso.secret.url"));
    Properties kernel = kernelProperties(url);
    assertEquals(12, kernel.size());
    kernel.forEach((name, value) -> assertEquals(value, system.getProperty((String) name), (String) name));
  }

  @Test
  void theStrictModeOfTheFileOfExoPropertiesUrlAppliesToTheNextFiles() throws IOException {
    Path url = dir.resolve("url.properties");
    Files.writeString(url, EarlyPropertiesListener.SECRET_FILE_STRICT_PROPERTY + "=true\n");
    Files.writeString(dir.resolve("docker.properties"), "gatein.sso.pass=secret-file:" + dir.resolve("absent") + "\n");
    system.setProperty(EarlyPropertiesListener.PROPERTIES_URL_PROPERTY, "file:" + url);

    assertThrows(SecretFileException.class, () -> listener.apply(system));
  }

  @Test
  void theFileOfExoPropertiesUrlIsFoundLikeInTheKernel() throws IOException {
    Files.writeString(dir.resolve("url.properties"), "gatein.sso.a=1\n");
    Files.writeString(dir.resolve("url.xml"), """
        <?xml version="1.0" encoding="UTF-8"?>
        <!DOCTYPE properties SYSTEM "http://java.sun.com/dtd/properties.dtd">
        <properties><entry key="gatein.sso.x">2</entry></properties>
        """);
    Files.writeString(dir.resolve("url.txt"), "gatein.sso.t=3\n");
    String property = EarlyPropertiesListener.PROPERTIES_URL_PROPERTY;

    for (String url : List.of("file:${exo.conf.dir}/url.properties", "file://" + dir + "/url.properties",
                              "file:" + dir.toString().replace('/', '\\') + "\\url.properties")) {
      system.setProperty(property, url);
      system.remove("gatein.sso.a");
      assertEquals(List.of("gatein.sso.a"), listener.apply(system), url);
    }
    system.setProperty(property, "file:" + dir.resolve("url.xml"));
    assertEquals(List.of("gatein.sso.x"), listener.apply(system));

    for (String url : List.of("file:" + dir.resolve("url.txt"), "file:${undefined}/url.properties",
                              "file:" + dir.resolve("absent.properties"))) {
      system.setProperty(property, url);
      assertEquals(List.of(), logsOf(() -> assertTrue(listener.apply(system).isEmpty(), url)), url);
    }
    system.setProperty(property, "jar:/conf/url.properties");
    assertEquals(List.of("WARNING Property exo.properties.url is not a file: URL, the kernel reads it in the web "
        + "application: its properties are not exposed early"), logsOf(() -> assertTrue(listener.apply(system).isEmpty())));
  }
}
