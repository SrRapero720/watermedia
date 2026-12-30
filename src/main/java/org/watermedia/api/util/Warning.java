package org.watermedia.api.util;

import org.watermedia.WaterMedia;

/**
 * Something that did not stop the work but the user may want to know.
 *
 * @param code    a {@code WARN_*} constant of {@link WaterMedia}
 * @param message what happened, in plain English
 */
public record Warning(int code, String message) {}
