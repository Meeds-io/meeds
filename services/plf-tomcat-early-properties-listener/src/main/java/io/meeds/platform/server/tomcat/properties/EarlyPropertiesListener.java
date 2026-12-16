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

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;

import org.apache.catalina.Lifecycle;
import org.apache.catalina.LifecycleEvent;
import org.apache.catalina.LifecycleListener;
import org.apache.juli.logging.Log;
import org.apache.juli.logging.LogFactory;

/**
 * Exposes some properties of <code>exo.properties</code> as JVM system
 * properties, before Tomcat deploys any web application.
 * <p>
 * Tomcat resolves the <code>${...}</code> of the <code>context.xml</code> of
 * the portal web application (e.g. <code>${gatein.sso.valve.class}</code>) from
 * the system properties only, when the host deploys it. Libraries started by
 * that deployment (e.g. the SAML valve parsing <code>picketlink-sp.xml</code>)
 * do the same. The kernel reads <code>exo.properties</code> later, when it
 * creates the portal containers, so a property set only in that file was
 * not seen by them and had to be a <code>-D</code> option.
 * <p>
 * Declare it as a listener of the <code>Server</code> in
 * <code>server.xml</code>. It reads the files once, on the
 * <code>BEFORE_INIT</code> event of the server, and:
 * <ul>
 * <li>reads <code>docker.properties</code> then <code>exo.properties</code> of
 * <code>exo.conf.dir</code> (the second one wins, like in the kernel), or the
 * single file of <code>exo.properties.early.file</code>; a missing file is
 * ignored;</li>
 * <li>only copies the properties whose name starts with one of the prefixes of
 * <code>exo.properties.early.prefixes</code> (comma separated, default
 * <code>gatein.sso.</code>, <code>*</code> for all of them, empty to
 * disable the listener);</li>
 * <li>never replaces a property that is already set, so a <code>-D</code>
 * option wins for Tomcat and the libraries it starts. The kernel, which
 * starts later, does replace a <code>-D</code> option by the value of the
 * file: a name-only warning is logged when both differ, avoid setting the
 * same property in both places;</li>
 * <li>resolves <code>${name}</code> and <code>${name:default}</code> from the
 * system properties, then from the files (the kernel looks in the files
 * first), with the same syntax as the kernel (a default is everything after
 * the first colon, <code>\{</code> and <code>\}</code> are unescaped there, an
 * empty <code>${}</code> is kept), and <code>secret-file:</code> values, also when they are referenced by
 * another value;</li>
 * <li>skips a property it cannot resolve (the kernel would substitute
 * nothing), with a warning; the kernel's special variables
 * <code>exo.container.name</code> and <code>portal.container.*</code> are not
 * resolved. When <code>exo.properties.secretFile.strict</code> is
 * <code>true</code> the server does not start if the secret file of a
 * property it would set cannot be read, like the kernel: the listener logs
 * the error and stops the JVM (status 1), because Tomcat only logs a failed
 * initialization of the server and starts anyway, unless it is started with
 * <code>-Dorg.apache.catalina.startup.EXIT_ON_INIT_FAILURE=true</code>.</li>
 * </ul>
 * The values are never logged, but they become system properties, visible to
 * JMX, <code>jcmd</code> and heap dumps from the start of Tomcat: the kernel
 * does the same later. The files are limited to 1 MiB and a secret to 64 KiB.
 */
public final class EarlyPropertiesListener implements LifecycleListener {

  /** System property holding the file to read, instead of the default one. */
  public static final String  FILE_PROPERTY       = "exo.properties.early.file";

  /** System property holding the prefixes of the names to copy. */
  public static final String  PREFIXES_PROPERTY   = "exo.properties.early.prefixes";

  /** Prefixes used when {@link #PREFIXES_PROPERTY} is not set. */
  public static final String  DEFAULT_PREFIXES    = "gatein.sso.";

  /** System property of the configuration directory of the platform. */
  public static final String  CONF_DIR_PROPERTY   = "exo.conf.dir";

  /** Prefix of a value referencing a file holding the real value. */
  public static final String  SECRET_FILE_PREFIX  = "secret-file:";

  /** System property making an unreadable secret file fail the startup. */
  public static final String  SECRET_FILE_STRICT_PROPERTY = "exo.properties.secretFile.strict";

  /** Names of the files of the configuration directory, the last one wins. */
  private static final String[] PROPERTIES_FILES   = {"docker.properties", "exo.properties"};

  /** Maximum size of a properties file. */
  private static final long   MAX_FILE_SIZE        = 1024L * 1024L;

  /** Maximum size of a secret file. */
  private static final long   MAX_SECRET_SIZE      = 64L * 1024L;

  /** Depth after which a chain of references is taken for a cycle. */
  private static final int    MAX_RESOLUTION_DEPTH = 10;

  /** Logger of the listener. */
  private static final Log    LOG                  = LogFactory.getLog(EarlyPropertiesListener.class);

  /** Stops the JVM in strict mode, replaced in the tests. */
  private static final AtomicReference<IntConsumer> EXIT = new AtomicReference<>(System::exit);

  /** Whether the file was already read. */
  private boolean             done;

  @Override
  public void lifecycleEvent(LifecycleEvent event) {
    if (Lifecycle.BEFORE_INIT_EVENT.equals(event.getType()) && !done) {
      done = true;
      try {
        apply(System.getProperties());
      } catch (SecretFileException e) {
        throw e; // strict mode: do not start with a missing secret
      } catch (RuntimeException e) { // NOSONAR: never prevent Tomcat to start for another reason
        LOG.error("Cannot expose the properties of exo.properties as system properties", e);
      }
    }
  }

  private static SecretFiles secretFiles(boolean alreadySet, boolean strict) {
    if (alreadySet) {
      return SecretFiles.SKIP;
    }
    return strict ? SecretFiles.REQUIRE : SecretFiles.READ;
  }

  static void exitWith(IntConsumer exitHook) {
    EXIT.set(exitHook);
  }

  /**
   * Copies the matching properties of the file into the given properties.
   *
   * @param target the system properties
   * @return the names of the properties that were set
   */
  List<String> apply(Properties target) {
    List<String> prefixes = prefixes(target.getProperty(PREFIXES_PROPERTY));
    if (prefixes.isEmpty()) {
      return List.of();
    }
    Properties content = new Properties();
    List<Path> files = files(target);
    for (Path file : files) {
      read(file, content);
    }
    if (content.isEmpty()) {
      LOG.debug("No properties to read early in " + files);
      return List.of();
    }
    boolean strict = Boolean.parseBoolean(target.getProperty(SECRET_FILE_STRICT_PROPERTY,
                                                             content.getProperty(SECRET_FILE_STRICT_PROPERTY)));
    List<String> applied = new ArrayList<>();
    for (String name : new TreeSet<>(content.stringPropertyNames())) {
      if (matches(name, prefixes)) {
        String current = target.getProperty(name);
        // A secret file is not read for a property that is already set
        SecretFiles secrets = secretFiles(current != null, strict);
        String value = value(name, content, target, secrets);
        if (current != null) {
          if (value != null && !value.equals(current)) {
            LOG.warn("Property " + name + " is set by a system property and differs in the properties file: "
                + "Tomcat uses the system property, the kernel will replace it by the file value");
          }
        } else if (value != null) {
          target.setProperty(name, value);
          applied.add(name);
        }
      }
    }
    if (!applied.isEmpty()) {
      LOG.info("Properties of " + files + " exposed as system properties before the web applications are deployed: "
          + applied);
    }
    return applied;
  }

  private static void read(Path file, Properties content) {
    try {
      if (!Files.isRegularFile(file)) {
        return;
      }
      if (Files.size(file) > MAX_FILE_SIZE) {
        LOG.warn("Ignoring " + file + ": larger than " + MAX_FILE_SIZE + " bytes");
        return;
      }
      try (InputStream in = Files.newInputStream(file)) {
        content.load(in);
      }
    } catch (IOException | IllegalArgumentException e) {
      LOG.warn("Cannot read " + file + ": " + e.getMessage());
    }
  }

  private static List<String> prefixes(String configured) {
    String value = configured == null ? DEFAULT_PREFIXES : configured;
    List<String> prefixes = new ArrayList<>();
    for (String prefix : value.split(",")) {
      if (!prefix.isBlank()) {
        prefixes.add(prefix.trim());
      }
    }
    return prefixes;
  }

  private static List<Path> files(Properties target) {
    String file = unquote(target.getProperty(FILE_PROPERTY));
    if (file != null && !file.isBlank()) {
      return List.of(Paths.get(file));
    }
    String dir = unquote(target.getProperty(CONF_DIR_PROPERTY));
    List<Path> files = new ArrayList<>();
    if (dir != null && !dir.isBlank()) {
      for (String name : PROPERTIES_FILES) {
        files.add(Paths.get(dir, name));
      }
    }
    return files;
  }

  private static String unquote(String value) {
    if (value != null && value.length() > 1 && value.startsWith("\"") && value.endsWith("\"")) {
      return value.substring(1, value.length() - 1);
    }
    return value;
  }

  private static boolean matches(String name, List<String> prefixes) {
    return prefixes.stream().anyMatch(p -> "*".equals(p) || name.startsWith(p));
  }

  private static String value(String name, Properties content, Properties target, SecretFiles secrets) {
    String raw = content.getProperty(name);
    String value = raw != null && raw.startsWith(SECRET_FILE_PREFIX) ? secret(name, raw, secrets)
                                                                    : resolve(raw, content, target, 0, secrets);
    if (value == null && secrets != SecretFiles.SKIP && !(raw != null && raw.startsWith(SECRET_FILE_PREFIX))) {
      LOG.warn("Property " + name + " not exposed early: it cannot be resolved");
    }
    return value;
  }

  private static String secret(String name, String raw, SecretFiles secrets) {
    if (secrets == SecretFiles.SKIP) {
      return null;
    }
    try {
      Path path = Paths.get(raw.substring(SECRET_FILE_PREFIX.length()).trim());
      if (Files.size(path) > MAX_SECRET_SIZE) {
        throw new IOException("too large");
      }
      return stripLineBreaks(Files.readString(path, StandardCharsets.UTF_8));
    } catch (IOException | RuntimeException e) {
      String message = "Property " + name + " not exposed early: its secret file cannot be read ("
          + e.getClass().getSimpleName() + ")";
      if (secrets == SecretFiles.REQUIRE) {
        LOG.error(message);
        // Tomcat only logs the failed initialization of the server, then starts anyway
        // (EXIT_ON_INIT_FAILURE is read before any listener exists): stop the JVM
        EXIT.get().accept(1);
        throw new SecretFileException(message);
      }
      LOG.warn(message);
      return null;
    }
  }

  /**
   * Finds the end of a reference, like the kernel: the first <code>}</code>
   * not preceded by an odd number of backslashes.
   *
   * @param value the value holding the reference
   * @param from the index of the start of the reference
   * @return the index of the closing bracket, or -1 when there is none
   */
  private static int closing(String value, int from) {
    for (int i = from; i < value.length(); i++) {
      if (value.charAt(i) == '}' && !escaped(value, i)) {
        return i;
      }
    }
    return -1;
  }

  /**
   * Tells whether the character is escaped, that is preceded by an odd number
   * of backslashes.
   *
   * @param value the value holding the character
   * @param index the index of the character
   * @return true when it is escaped
   */
  private static boolean escaped(String value, int index) {
    int backslashes = 0;
    while (index - 1 - backslashes >= 0 && value.charAt(index - 1 - backslashes) == '\\') {
      backslashes++;
    }
    return backslashes % 2 == 1;
  }

  private static String stripLineBreaks(String value) {
    int end = value.length();
    while (end > 0 && (value.charAt(end - 1) == '\n' || value.charAt(end - 1) == '\r')) {
      end--;
    }
    return value.substring(0, end);
  }

  /**
   * Replaces the <code>${name}</code> and <code>${name:default}</code> of a
   * value.
   *
   * @param value the value to resolve
   * @param content the properties of the files
   * @param target the system properties
   * @param depth the depth of the references followed to get here
   * @param secrets whether secret files are read, and whether an unreadable one fails
   * @return the value, or null when a reference has neither a value nor a
   *         default
   */
  private static String resolve(String value, Properties content, Properties target, int depth, SecretFiles secrets) {
    if (value == null || depth > MAX_RESOLUTION_DEPTH) {
      return null;
    }
    if (value.startsWith(SECRET_FILE_PREFIX)) {
      return secret("(referenced)", value, secrets);
    }
    StringBuilder result = new StringBuilder();
    int index = 0;
    while (index < value.length()) {
      int start = value.indexOf("${", index);
      int end = start < 0 ? -1 : closing(value, start);
      if (end < 0) {
        result.append(value, index, value.length());
        break;
      }
      result.append(value, index, start);
      String reference = value.substring(start + 2, end);
      if (reference.isEmpty()) {
        result.append("${}");
      } else {
        String replacement = replacement(reference, content, target, depth, secrets);
        if (replacement == null) {
          return null;
        }
        result.append(replacement);
      }
      index = end + 1;
    }
    return result.toString();
  }

  private static String replacement(String reference, Properties content, Properties target, int depth,
                                    SecretFiles secrets) {
    int separator = reference.indexOf(':');
    String key = separator < 0 ? reference : reference.substring(0, separator);
    String fallback = separator < 0 ? null : reference.substring(separator + 1).replace("\\{", "{").replace("\\}", "}");
    String replacement = target.getProperty(key);
    if (replacement == null) {
      replacement = resolve(content.getProperty(key), content, target, depth + 1, secrets);
    }
    return replacement == null ? fallback : replacement;
  }

  /** What to do with the secret files met while resolving a value. */
  private enum SecretFiles {
    /** Do not read them: the property is already set. */
    SKIP,
    /** Read them, skip the property when one cannot be read. */
    READ,
    /** Read them, stop the server when one cannot be read. */
    REQUIRE
  }

  /** Raised in strict mode when a secret file cannot be read. */
  static final class SecretFileException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    SecretFileException(String message) {
      super(message);
    }
  }

}
