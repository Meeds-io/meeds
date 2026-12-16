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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

import org.apache.catalina.Lifecycle;
import org.apache.catalina.LifecycleEvent;
import org.apache.catalina.core.StandardServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EarlyPropertiesListenerTest {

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
    Files.writeString(dir.resolve("exo.properties"), content);
  }

  @Test
  void ssoPropertiesAreSetAndOthersAreNot() throws IOException {
    write("gatein.sso.valve.class=a.B\nexo.other=x\n");

    List<String> applied = listener.apply(system);

    assertEquals(List.of("gatein.sso.valve.class"), applied);
    assertEquals("a.B", system.getProperty("gatein.sso.valve.class"));
    assertNull(system.getProperty("exo.other"));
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
  void thePrefixesCanBeChangedOrExtendedToAllOrEmptiedToDisable() throws IOException {
    write("gatein.sso.a=1\nexo.b=2\nother.c=3\n");

    system.setProperty(EarlyPropertiesListener.PREFIXES_PROPERTY, "exo., other.");
    assertEquals(List.of("exo.b", "other.c"), listener.apply(system));

    system.setProperty("exo.b", "");
    Properties all = new Properties();
    all.setProperty(EarlyPropertiesListener.CONF_DIR_PROPERTY, dir.toString());
    all.setProperty(EarlyPropertiesListener.PREFIXES_PROPERTY, "*");
    assertEquals(List.of("exo.b", "gatein.sso.a", "other.c"), listener.apply(all));

    Properties none = new Properties();
    none.setProperty(EarlyPropertiesListener.CONF_DIR_PROPERTY, dir.toString());
    none.setProperty(EarlyPropertiesListener.PREFIXES_PROPERTY, "");
    assertTrue(listener.apply(none).isEmpty());
    assertNull(none.getProperty("gatein.sso.a"));
  }

  @Test
  void aMissingFileOrDirectoryIsIgnoredAndAFileCanBeGiven() throws IOException {
    assertTrue(listener.apply(system).isEmpty());
    assertTrue(listener.apply(new Properties()).isEmpty());

    Path other = dir.resolve("other.properties");
    Files.writeString(other, "gatein.sso.a=1\n");
    system.setProperty(EarlyPropertiesListener.FILE_PROPERTY, other.toString());
    assertEquals(List.of("gatein.sso.a"), listener.apply(system));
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
  void aSecretReferencedInsideALongerValueIsResolved() throws IOException {
    Path secret = dir.resolve("secret");
    Files.writeString(secret, "s3cr3t\n");
    write("gatein.sso.z.pass=secret-file:" + secret + "\ngatein.sso.a.url=user:${gatein.sso.z.pass}@host\n");

    listener.apply(system);

    assertEquals("user:s3cr3t@host", system.getProperty("gatein.sso.a.url"));
  }

  @Test
  void anUnreadableSecretFailsTheStartInStrictMode() throws IOException {
    write("gatein.sso.pass=secret-file:" + dir.resolve("absent") + "\n");
    system.setProperty(EarlyPropertiesListener.SECRET_FILE_STRICT_PROPERTY, "true");

    List<Integer> exits = new java.util.ArrayList<>();
    EarlyPropertiesListener.exitWith(exits::add);
    try {
      assertThrows(EarlyPropertiesListener.SecretFileException.class, () -> listener.apply(system));
    } finally {
      EarlyPropertiesListener.exitWith(System::exit);
    }
    assertEquals(List.of(1), exits);
    assertNull(system.getProperty("gatein.sso.pass"));
  }

  @Test
  void aFileLargerThanTheLimitIsIgnored() throws IOException {
    write("gatein.sso.a=" + "x".repeat(1024 * 1024 + 1) + "\n");

    assertTrue(listener.apply(system).isEmpty());
  }

  @Test
  void aJvmOptionDifferingFromTheFileIsKept() throws IOException {
    write("gatein.sso.a=file\n");
    system.setProperty("gatein.sso.a", "jvm");

    assertTrue(listener.apply(system).isEmpty());
    assertEquals("jvm", system.getProperty("gatein.sso.a"));
  }

  @Test
  void aMalformedFileIsIgnored() throws IOException {
    write("gatein.sso.a=\\u12\n");

    assertTrue(listener.apply(system).isEmpty());
  }

  @Test
  void aSecretLargerThanTheLimitIsSkipped() throws IOException {
    Path secret = dir.resolve("secret");
    Files.writeString(secret, "x".repeat(64 * 1024 + 1));
    write("gatein.sso.pass=secret-file:" + secret + "\n");

    assertTrue(listener.apply(system).isEmpty());
  }

  @Test
  void theServerStartFailsOnAStrictSecretAndSurvivesAnyOtherFailure() throws IOException {
    String[] names = { EarlyPropertiesListener.CONF_DIR_PROPERTY, EarlyPropertiesListener.FILE_PROPERTY,
        EarlyPropertiesListener.SECRET_FILE_STRICT_PROPERTY };
    String[] previous = new String[names.length];
    for (int i = 0; i < names.length; i++) {
      previous[i] = System.getProperty(names[i]);
    }
    List<Integer> exits = new java.util.ArrayList<>();
    EarlyPropertiesListener.exitWith(exits::add);
    try {
      LifecycleEvent event = new LifecycleEvent(new StandardServer(), Lifecycle.BEFORE_INIT_EVENT, null);
      write("gatein.sso.pass=secret-file:" + dir.resolve("absent") + "\n");
      System.setProperty(EarlyPropertiesListener.CONF_DIR_PROPERTY, dir.toString());
      System.setProperty(EarlyPropertiesListener.SECRET_FILE_STRICT_PROPERTY, "true");
      assertThrows(EarlyPropertiesListener.SecretFileException.class, () -> new EarlyPropertiesListener().lifecycleEvent(event));
      assertEquals(List.of(1), exits);

      System.setProperty(EarlyPropertiesListener.FILE_PROPERTY, "invalid\0path");
      new EarlyPropertiesListener().lifecycleEvent(event);
    } finally {
      EarlyPropertiesListener.exitWith(System::exit);
      for (int i = 0; i < names.length; i++) {
        if (previous[i] == null) {
          System.clearProperty(names[i]);
        } else {
          System.setProperty(names[i], previous[i]);
        }
      }
    }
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
    EarlyPropertiesListener.exitWith(status -> {
      throw new AssertionError("must not exit");
    });

    try {
      assertTrue(listener.apply(system).isEmpty());
    } finally {
      EarlyPropertiesListener.exitWith(System::exit);
    }
    assertEquals("jvm", system.getProperty("gatein.sso.pass"));
  }

  @Test
  void aSecretReachedThroughAReferenceIsNotReadForAPropertyAlreadySet() throws IOException {
    Path secret = dir.resolve("secret");
    Files.writeString(secret, "s3cr3t");
    // other.b is not exposed itself: only the property already set could make the secret be read
    write("gatein.sso.a=${other.b}\nother.b=secret-file:" + secret + "\n");
    system.setProperty("gatein.sso.a", "jvm");
    List<String> logged = new java.util.ArrayList<>();
    java.util.logging.Handler handler = new java.util.logging.Handler() {
      @Override
      public void publish(java.util.logging.LogRecord entry) {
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
    java.util.logging.Logger logger = java.util.logging.Logger.getLogger(EarlyPropertiesListener.class.getName());
    logger.addHandler(handler);
    try {
      assertTrue(listener.apply(system).isEmpty());
    } finally {
      logger.removeHandler(handler);
    }

    // the old behaviour read the secret to compare it with the property already set, and warned
    assertTrue(logged.stream().noneMatch(m -> m.contains("differs")), logged.toString());
    assertEquals("jvm", system.getProperty("gatein.sso.a"));
  }
}
