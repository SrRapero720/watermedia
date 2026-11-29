package org.watermedia.api.codecs.readers.svg;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

// A PARSED SVG ELEMENT: ITS LOCAL TAG NAME (NO NAMESPACE PREFIX), THE PRESENTATION ATTRIBUTES WITH THE INLINE style
// DECLARATIONS OVERLAID AND THE CHILDREN FILLED DURING PARSING. THE RENDERER DISPATCHES ON tag
record SvgNode(String tag, Map<String, String> attrs, List<SvgNode> children) {
    SvgNode(final String tag, final Map<String, String> attrs) {
        this(tag, attrs, new ArrayList<>());
    }

    String attr(final String name) {
        return this.attrs.get(name);
    }
}
