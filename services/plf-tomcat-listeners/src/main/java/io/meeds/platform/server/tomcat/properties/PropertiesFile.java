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
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;

import org.apache.juli.logging.Log;
import org.apache.juli.logging.LogFactory;

/**
 * A properties file {@link EarlyPropertiesListener} reads, as the kernel reads
 * it.
 *
 * @param url its URL
 * @param lines its properties, in the order of its lines
 * @param secrets whether the kernel reads its secret files
 * @param strict whether an unreadable secret file of it fails the start
 */
record PropertiesFile(URL url, Map<String, String> lines, boolean secrets, boolean strict) {

  /** Logger of the listener, which these messages belong to. */
  private static final Log LOG = LogFactory.getLog(EarlyPropertiesListener.class);

  /**
   * Reads the file of a <code>secret-file:</code> value.
   *
   * @param name the name of the property
   * @param text the value, its references resolved, or null
   * @param read false when the property is already set: the secret file is not
   *          read then
   * @return the content of the file, the text itself when it names none or when
   *         this file is used as it is, or null when there is no text or no
   *         readable file
   */
  String secretOrText(String name, String text, boolean read) {
    if (text == null || !text.startsWith(EarlyPropertiesListener.SECRET_FILE_PREFIX) || !secrets) {
      return text;
    }
    return read ? secret(name, text) : null;
  }

  private String secret(String name, String value) {
    try {
      Path path = Paths.get(value.substring(EarlyPropertiesListener.SECRET_FILE_PREFIX.length()).trim());
      // Like the kernel (ExtendedPropertyConfigurator): an invalid UTF-8 byte is replaced, not refused
      return stripLineBreaks(new String(Files.readAllBytes(path), StandardCharsets.UTF_8));
    } catch (IOException | RuntimeException e) {
      String message = "The secret file of property " + name + " cannot be read (" + e.getClass().getSimpleName() + ")";
      if (strict) {
        LOG.error(message);
        throw new SecretFileException(message);
      }
      LOG.warn(message);
      return null;
    }
  }

  private static String stripLineBreaks(String value) {
    int end = value.length();
    while (end > 0 && (value.charAt(end - 1) == '\n' || value.charAt(end - 1) == '\r')) {
      end--;
    }
    return value.substring(0, end);
  }
}
