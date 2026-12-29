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

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;

import org.apache.catalina.Lifecycle;
import org.apache.catalina.LifecycleEvent;
import org.apache.catalina.LifecycleListener;
import org.apache.juli.logging.Log;
import org.apache.juli.logging.LogFactory;

/**
 * Exposes the <code>gatein.sso.</code> properties of the properties files of
 * the platform as JVM system properties, before Tomcat deploys any web
 * application.
 * <p>
 * Tomcat resolves the <code>${...}</code> of the <code>context.xml</code> of
 * the portal web application (e.g. <code>${gatein.sso.valve.class}</code>) from
 * the system properties only, when the host deploys it. Libraries started by
 * that deployment (e.g. the SAML valve parsing <code>picketlink-sp.xml</code>)
 * do the same. The kernel writes the content of the properties files to the
 * system properties when it builds its root container, that is when the first
 * web application that starts the kernel is deployed. The server of the
 * platform deploys the web applications in parallel and in no given order, so a
 * portal deployed among the first ones would read the placeholders instead of
 * the values.
 * <p>
 * Declare it as a listener of the <code>Server</code> in
 * <code>server.xml</code>. It reads the files once, on the
 * <code>BEFORE_INIT</code> event of the server, and:
 * <ul>
 * <li>reads the files the kernel reads, in its order, a later file winning:
 * the file of the <code>exo.properties.url</code> system property, then
 * <code>docker.properties</code> and <code>exo.properties</code> of
 * <code>exo.conf.dir</code>. A missing file is ignored, a malformed one is
 * ignored as a whole, and the file of <code>exo.properties.url</code> is read
 * only when its name ends with <code>.properties</code> or <code>.xml</code>,
 * like in the kernel. That file is read only when its URL is a
 * <code>file:</code> one: the kernel finds the other ones in the web
 * application, which does not exist yet, so a warning says that their
 * properties are not exposed early;</li>
 * <li>only sets the properties whose name starts with
 * <code>gatein.sso.</code>;</li>
 * <li>never replaces a property that is already set, such as a <code>-D</code>
 * option. The kernel does replace it by the value of the file when it builds its
 * root container, so the portal is deployed with the one or the other: set a
 * property in one place only. A warning names a property whose two values
 * differ, unless the file gives it a secret, which is not read then;</li>
 * <li>resolves <code>${name}</code> and <code>${name:default}</code> with the
 * syntax of the kernel (a default is everything after the first colon,
 * <code>\{</code> and <code>\}</code> are unescaped there, an empty
 * <code>${}</code> is kept), and finds the value of a reference where the
 * kernel finds it when the portal container reads the files again, after the
 * root container: the lines above in the same file, then the files read before
 * it, the last one first, then the files read after it, the last one first,
 * then the lines below. One difference: the system properties come first,
 * where the kernel looks in the lines above first, so a <code>-D</code> option
 * also applies to the values that reference it;</li>
 * <li>then reads the file of a <code>secret-file:</code> value of
 * <code>docker.properties</code> or <code>exo.properties</code>, also when a
 * value of another file, or a line above it in the same file, references it. A
 * line below it in the same file gets its <code>secret-file:</code> text,
 * which is then read as its own secret when its value starts with the
 * reference, like in the kernel, which resolves the references of a whole file
 * before it reads its secret files. The values of the file of
 * <code>exo.properties.url</code> are used as they are, its secret files are
 * not read. An unreadable secret leaves the value of the previous file;</li>
 * <li>skips, with a warning, a property holding a reference it cannot resolve.
 * The kernel keeps such a value as it is written, or drops the reference when
 * another one of the same value is resolved. The kernel's special variables
 * <code>container.name.suffix</code> and <code>portal.container.*</code> are
 * not resolved;</li>
 * <li>throws an exception when the secret file of a property it would set
 * cannot be read and <code>exo.properties.secretFile.strict</code> is
 * <code>true</code> for the file holding the secret, that is set by a
 * <code>-D</code> option or in a file read before it, like the kernel when it
 * builds its root container. Tomcat 11 then stops with status 1, for the
 * <code>run</code> and <code>start</code> commands of <code>catalina.sh</code>,
 * the ones <code>start_eXo.sh</code> uses: both run <code>Bootstrap
 * start</code> (catalina.sh:349-357 for <code>run</code> and :422 for
 * <code>start</code> in Tomcat 11.0.27), which makes the server
 * await (Bootstrap.java:480), so that <code>Catalina.load()</code> throws the
 * failed initialization (Catalina.java:840-841) and <code>Bootstrap</code>
 * exits with status 1 (Bootstrap.java:501-509). A strict mode given by a
 * reference is resolved like the other values, so a reference to a line below
 * it counts too, where the root container of the kernel keeps the reference as
 * written and is not strict;</li>
 * <li>when <code>gatein.sso.valve.enabled</code> is <code>true</code>, gives
 * <code>gatein.sso.saml.config.file</code> and
 * <code>gatein.sso.picketlink.keystore</code> their defaults,
 * <code>saml2/picketlink-sp.xml</code> and
 * <code>saml2/jbid_test_keystore.jks</code> of <code>exo.conf.dir</code>, if
 * neither a system property nor the files set them. When the SAML plugin is
 * installed, the kernel gives them the same defaults, in the configuration of
 * the plugin.</li>
 * </ul>
 * The values are never logged, but they become system properties, visible to
 * JMX, <code>jcmd</code> and heap dumps from the start of Tomcat, like every
 * property the kernel reads from these files.
 */
public final class EarlyPropertiesListener implements LifecycleListener {

  /** System property of the configuration directory of the platform. */
  public static final String  CONF_DIR_PROPERTY           = "exo.conf.dir";

  /** System property of a properties file the kernel reads before the ones of the configuration directory. */
  public static final String  PROPERTIES_URL_PROPERTY     = "exo.properties.url";

  /** Prefix of a value referencing a file holding the real value. */
  public static final String  SECRET_FILE_PREFIX          = "secret-file:";

  /** System property making an unreadable secret file fail the startup. */
  public static final String  SECRET_FILE_STRICT_PROPERTY = "exo.properties.secretFile.strict";

  /** Prefix of the names of the properties the listener sets. */
  private static final String PREFIX                      = "gatein.sso.";

  /** Property enabling the SSO valve of the portal. */
  private static final String VALVE_ENABLED_PROPERTY      = "gatein.sso.valve.enabled";

  /** Prefix of the URL of a file. */
  private static final String FILE_URL_PREFIX             = "file:";

  /**
   * Files the SAML valve needs when it starts, relative to the configuration
   * directory, by the name of their property: same values as in the SAML plugin.
   */
  private static final SortedMap<String, String> DEFAULT_SAML_FILES =
      Collections.unmodifiableSortedMap(new TreeMap<>(Map.of("gatein.sso.saml.config.file", "/saml2/picketlink-sp.xml",
                                                             "gatein.sso.picketlink.keystore", "/saml2/jbid_test_keystore.jks")));

  /** Names of the files of the configuration directory, the last one wins. */
  private static final String[] PROPERTIES_FILES          = {"docker.properties", "exo.properties"};

  /** Logger of the listener. */
  private static final Log    LOG                         = LogFactory.getLog(EarlyPropertiesListener.class);

  /** Whether the file was already read. */
  private boolean             done;

  @Override
  public void lifecycleEvent(LifecycleEvent event) {
    if (Lifecycle.BEFORE_INIT_EVENT.equals(event.getType()) && !done) {
      done = true;
      try {
        apply(System.getProperties());
      } catch (SecretFileException e) {
        throw e; // strict mode: Tomcat fails its initialization, see the Javadoc of the class
      } catch (RuntimeException e) { // NOSONAR: never prevent Tomcat to start for another reason
        LOG.error("Cannot expose the properties of exo.properties as system properties", e);
      }
    }
  }

  /**
   * Copies the matching properties of the files into the given properties, then
   * gives the files of the SAML valve their defaults when it needs them.
   *
   * @param target the system properties
   * @return the names of the properties that were set
   */
  List<String> apply(Properties target) {
    List<PropertiesFile> files = files(target);
    SortedMap<String, String> values = values(files, target);
    List<String> applied = new ArrayList<>();
    values.forEach((name, value) -> {
      String current = target.getProperty(name);
      if (current == null && value != null) {
        target.setProperty(name, value);
        applied.add(name);
      } else if (current == null) {
        LOG.warn("Property " + name + " not exposed early: it cannot be resolved");
      } else if (value != null && !value.equals(current)) {
        LOG.warn("Property " + name + " is set by a system property and, with another value, in the properties files: "
            + "the system property applies until the kernel reads the files, then their value replaces it. "
            + "Set it in one place only");
      }
    });
    if (!applied.isEmpty()) {
      LOG.info("Properties of " + files.stream().map(PropertiesFile::url).toList()
          + " exposed as system properties before the web applications are deployed: " + applied);
    }
    applied.addAll(setDefaultSamlFiles(values.keySet(), target));
    return applied;
  }

  /**
   * Gets the values of the matching properties of the files, applied one after
   * the other like in the kernel.
   *
   * @param files the files, in the order the kernel reads them
   * @param target the system properties
   * @return the value of each property, null when there is none
   */
  private static SortedMap<String, String> values(List<PropertiesFile> files, Properties target) {
    SortedMap<String, String> values = new TreeMap<>();
    Resolver resolver = new Resolver(files, target);
    for (int file = 0; file < files.size(); file++) {
      for (String name : files.get(file).lines().keySet()) {
        if (name.startsWith(PREFIX)) {
          // A secret file is not read for a property that is already set
          boolean read = target.getProperty(name) == null;
          String text = resolver.text(name, file, 0, read);
          String value = files.get(file).secretOrText(name, text, read);
          if (value == null && text != null) {
            values.putIfAbsent(name, null); // an unreadable secret leaves the value of the previous file
          } else {
            values.put(name, value);
          }
        }
      }
    }
    return values;
  }

  /**
   * Gives the files of the SAML valve their defaults when the SSO valve is
   * enabled and they are set nowhere: the valve would otherwise get the
   * placeholder of the <code>context.xml</code> of the portal, or not find the
   * one of <code>picketlink-sp.xml</code>, and the portal would not be deployed.
   *
   * @param names the names of the matching properties of the files
   * @param target the system properties
   * @return the names of the properties that were set
   */
  private static List<String> setDefaultSamlFiles(Set<String> names, Properties target) {
    String dir = confDir(target);
    if (dir == null || !Boolean.parseBoolean(target.getProperty(VALVE_ENABLED_PROPERTY))) {
      return List.of();
    }
    List<String> applied = new ArrayList<>();
    DEFAULT_SAML_FILES.forEach((name, file) -> {
      if (!names.contains(name) && target.getProperty(name) == null) {
        target.setProperty(name, dir + file);
        applied.add(name);
        LOG.info("Property " + name + " is not set: it gets its default, " + file + " in the directory of "
            + CONF_DIR_PROPERTY);
      }
    });
    return applied;
  }

  /**
   * Reads the files the kernel reads, in its order.
   *
   * @param target the system properties
   * @return the files, missing ones included
   */
  private static List<PropertiesFile> files(Properties target) {
    List<PropertiesFile> files = new ArrayList<>();
    // The kernel reads the strict mode before each file: the one a file sets applies to the next ones
    String strict = target.getProperty(SECRET_FILE_STRICT_PROPERTY);
    URL url = propertiesUrl(target);
    if (url != null) {
      // Read first by the kernel (PropertyConfigurator), as it is: its secret files are not read
      Map<String, String> lines = read(url);
      files.add(new PropertiesFile(url, lines, false, false));
      strict = strictMode(files, target, strict);
    }
    String dir = confDir(target);
    if (dir != null) {
      for (String name : PROPERTIES_FILES) {
        URL file = fileUrl(FILE_URL_PREFIX + dir + "/" + name);
        Map<String, String> lines = read(file);
        files.add(new PropertiesFile(file, lines, true, Boolean.parseBoolean(strict)));
        strict = strictMode(files, target, strict);
      }
    }
    return files;
  }

  /**
   * Gets the strict mode once the last of the files is read, its references
   * resolved like the other values.
   *
   * @param files the files read so far
   * @param target the system properties
   * @param previous the strict mode before the last file
   * @return the strict mode the last file sets, null when it holds a reference
   *         that cannot be resolved, or the previous one when the file does not
   *         set it
   */
  private static String strictMode(List<PropertiesFile> files, Properties target, String previous) {
    int last = files.size() - 1;
    if (!files.get(last).lines().containsKey(SECRET_FILE_STRICT_PROPERTY)) {
      return previous;
    }
    return new Resolver(files, target).text(SECRET_FILE_STRICT_PROPERTY, last, 0, false);
  }

  /**
   * Gets the URL of the file of <code>exo.properties.url</code>, its references
   * resolved from the system properties like in the kernel.
   *
   * @param target the system properties
   * @return the URL, or null when there is none or when it is not a file
   */
  private static URL propertiesUrl(Properties target) {
    String url = target.getProperty(PROPERTIES_URL_PROPERTY);
    if (url == null) {
      return null;
    }
    if (!url.startsWith(FILE_URL_PREFIX)) {
      LOG.warn("Property " + PROPERTIES_URL_PROPERTY + " is not a file: URL, the kernel reads it in the web application: "
          + "its properties are not exposed early");
      return null;
    }
    String resolved = Resolver.substitute(url, target::getProperty);
    return resolved == null ? null : fileUrl(resolved);
  }

  /**
   * Gets the URL of a file like the kernel (ConfigurationManagerImpl): the
   * backslashes replaced by slashes, the path after <code>file:///</code>.
   *
   * @param url a URL starting with <code>file:</code>
   * @return the URL
   */
  @SuppressWarnings("deprecation") // like the kernel, accepts a path that is not a valid URI
  private static URL fileUrl(String url) {
    String path = url.replace('\\', '/').substring(FILE_URL_PREFIX.length());
    try {
      // file:, file:/, file:// and file:/// before the same path name the same file
      return new URL("file:///" + path.replaceFirst("^/{1,3}", ""));
    } catch (MalformedURLException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Reads a properties file like the kernel: a <code>.properties</code> one, or
   * else a <code>.xml</code> one in the XML format of the properties.
   *
   * @param url the URL of the file
   * @return its properties in the order of its lines, empty when it is missing,
   *         malformed or of another format
   */
  private static Map<String, String> read(URL url) {
    boolean text = endsWithIgnoreCase(url.getPath(), ".properties");
    if (!text && !endsWithIgnoreCase(url.getFile(), ".xml")) {
      return Map.of();
    }
    Map<String, String> lines = new LinkedHashMap<>();
    Properties properties = new Properties() {
      private static final long serialVersionUID = 1L;

      @Override
      public synchronized Object put(Object key, Object value) {
        lines.remove(key); // a name set twice takes the place of its last line, like in the kernel
        return lines.put((String) key, (String) value);
      }
    };
    try (InputStream in = url.openStream()) {
      if (text) {
        properties.load(in);
      } else {
        properties.loadFromXML(in);
      }
      return lines;
    } catch (FileNotFoundException e) {
      return Map.of();
    } catch (IOException | IllegalArgumentException e) {
      LOG.warn("Cannot read " + url + " (" + e.getClass().getSimpleName() + ")");
      return Map.of();
    }
  }

  private static boolean endsWithIgnoreCase(String value, String suffix) {
    return value.regionMatches(true, value.length() - suffix.length(), suffix, 0, suffix.length());
  }

  private static String confDir(Properties target) {
    String dir = unquote(target.getProperty(CONF_DIR_PROPERTY));
    return dir == null || dir.isBlank() ? null : dir;
  }

  private static String unquote(String value) {
    if (value != null && value.length() > 1 && value.startsWith("\"") && value.endsWith("\"")) {
      return value.substring(1, value.length() - 1);
    }
    return value;
  }
}
