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

import java.util.List;
import java.util.Properties;
import java.util.function.UnaryOperator;

/**
 * Resolves the references of the values of the files {@link EarlyPropertiesListener}
 * reads, like the kernel.
 *
 * @param files the files, in the order the kernel reads them
 * @param target the system properties
 */
record Resolver(List<PropertiesFile> files, Properties target) {

  /** Depth after which a chain of references is taken for a cycle. */
  private static final int MAX_RESOLUTION_DEPTH = 10;

  /**
   * Gets the value of a property of a file, its references replaced.
   *
   * @param name the name of the property
   * @param file the index of the file
   * @param depth the depth of the references followed to get here
   * @param read false when the property is already set: no secret file is
   *          read then
   * @return the value, or null when a reference has neither a value nor a
   *         default
   */
  String text(String name, int file, int depth, boolean read) {
    if (depth > MAX_RESOLUTION_DEPTH) {
      return null;
    }
    return substitute(files.get(file).lines().get(name), key -> value(key, name, file, depth, read));
  }

  /**
   * Replaces the <code>${name}</code> and <code>${name:default}</code> of a
   * value, like the kernel.
   *
   * @param value the value
   * @param lookup gives the value of a name, or null
   * @return the value, or null when a reference has neither a value nor a
   *         default
   */
  static String substitute(String value, UnaryOperator<String> lookup) {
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
        int separator = reference.indexOf(':');
        String replacement = lookup.apply(separator < 0 ? reference : reference.substring(0, separator));
        if (replacement == null && separator < 0) {
          return null;
        }
        result.append(replacement == null ? reference.substring(separator + 1).replace("\\{", "{").replace("\\}", "}")
                                          : replacement);
      }
      index = end + 1;
    }
    return result.toString();
  }

  /**
   * Gets the value a property of a file references. The kernel reads the
   * files twice, for the root container then for the portal container: it
   * finds the lines above in the same file, then the system properties, which
   * hold the values the files read before it set in the second pass, else the
   * ones the files read after it, or the lines below, set in the first pass.
   * It sets nothing for an unreadable secret: the next of these files that
   * holds the property gives the value.
   *
   * @param key the name of the referenced property
   * @param name the name of the property holding the reference
   * @param file the index of its file
   * @param depth the depth of the references followed to get here
   * @param read false when the property is already set: no secret file is
   *          read then
   * @return the value, or null when there is none
   */
  private String value(String key, String name, int file, int depth, boolean read) {
    String value = target.getProperty(key);
    if (value != null) {
      return value;
    }
    if (isAbove(key, name, file)) {
      return text(key, file, depth + 1, read); // the kernel reads the secret files of a file after resolving it
    }
    // The files read before it, the last one first, then the ones read after it, the last one first, then its lines below
    for (int rank = 1; rank <= files.size(); rank++) {
      int other = Math.floorMod(file - rank, files.size());
      if (files.get(other).lines().containsKey(key) && (other != file || !key.equals(name))) {
        String text = text(key, other, depth + 1, read);
        String secretOrText = files.get(other).secretOrText(key, text, read);
        // Only a secret file read and found unreadable leaves the value to the next file
        if (secretOrText != null || text == null || !read) {
          return secretOrText;
        }
      }
    }
    return null;
  }

  private boolean isAbove(String key, String name, int file) {
    List<String> lines = List.copyOf(files.get(file).lines().keySet());
    int line = lines.indexOf(key);
    return line >= 0 && line < lines.indexOf(name);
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
}
