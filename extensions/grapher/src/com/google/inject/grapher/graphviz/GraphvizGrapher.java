/*
 * Copyright (C) 2008 Google Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.inject.grapher.graphviz;

import com.google.common.collect.ImmutableList;
import com.google.inject.Inject;
import com.google.inject.Key;
import com.google.inject.grapher.AbstractInjectorGrapher;
import com.google.inject.grapher.BindingEdge;
import com.google.inject.grapher.DependencyEdge;
import com.google.inject.grapher.ImplementationNode;
import com.google.inject.grapher.InstanceNode;
import com.google.inject.grapher.InterfaceNode;
import com.google.inject.grapher.NameFactory;
import com.google.inject.grapher.NodeId;
import com.google.inject.spi.InjectionPoint;

import java.io.PrintWriter;
import java.lang.reflect.Member;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;

/**
 * {@link com.google.inject.grapher.InjectorGrapher} implementation that writes out a Graphviz DOT
 * file of the graph. Dependencies are bound in {@link GraphvizModule}.
 *
 * <p>Specify the {@link PrintWriter} to output to with {@link #setOut(PrintWriter)}.
 *
 * @author phopkins@gmail.com (Pete Hopkins)
 * @since 4.0
 */
public class GraphvizGrapher
        extends AbstractInjectorGrapher
{
    private static final ImmutableList<ArrowType> ARROW_NORMAL_OPEN =
            ImmutableList.of(ArrowType.NORMAL_OPEN);
    private static final ImmutableList<ArrowType> ARROW_PROVIDER =
            ImmutableList.of(ArrowType.NORMAL_OPEN, ArrowType.NORMAL_OPEN);
    private static final ImmutableList<ArrowType> ARROW_CONVERTED_CONSTANT =
            ImmutableList.of(ArrowType.NORMAL_OPEN, ArrowType.DOT_OPEN);

    private final Map<NodeId, GraphvizNode> nodes = new HashMap<>();
    private final List<GraphvizEdge> edges = new ArrayList<>();
    private final NameFactory nameFactory;
    private final PortIdFactory portIdFactory;

    private PrintWriter out;
    private String rankdir = "TB";

    @Inject
    GraphvizGrapher(@Graphviz NameFactory nameFactory, @Graphviz PortIdFactory portIdFactory)
    {
        this.nameFactory = nameFactory;
        this.portIdFactory = portIdFactory;
    }

    @Override
    protected void reset()
    {
        nodes.clear();
        edges.clear();
    }

    public void setOut(PrintWriter out)
    {
        this.out = out;
    }

    public void setRankdir(String rankdir)
    {
        this.rankdir = rankdir;
    }

    @Override
    protected void postProcess()
    {
        start();

        for (GraphvizNode node : nodes.values()) {
            renderNode(node);
        }

        for (GraphvizEdge edge : edges) {
            renderEdge(edge);
        }

        finish();

        out.flush();
    }

    protected Map<String, String> getGraphAttributes()
    {
        Map<String, String> attrs = HashMap.newHashMap(1);
        attrs.put("rankdir", rankdir);
        return attrs;
    }

    protected void start()
    {
        out.println("digraph injector {");

        Map<String, String> attrs = getGraphAttributes();
        StringBuilder sb = new StringBuilder(64);
        sb.append("graph ");
        appendAttrString(sb, attrs);
        sb.append(';');
        out.println(sb);
    }

    protected void finish()
    {
        out.println("}");
    }

    protected void renderNode(GraphvizNode node)
    {
        Map<String, String> attrs = getNodeAttributes(node);
        StringBuilder sb = new StringBuilder(384);
        sb.append(node.getIdentifier()).append(' ');
        appendAttrString(sb, attrs);
        out.println(sb);
    }

    protected Map<String, String> getNodeAttributes(GraphvizNode node)
    {
        Map<String, String> attrs = HashMap.newHashMap(4);

        attrs.put("label", getNodeLabel(node));
        // remove most of the margin because the table has internal padding
        attrs.put("margin", "\"0.02,0\"");
        attrs.put("shape", node.getShape().toString());
        attrs.put("style", node.getStyle().toString());

        return attrs;
    }

    /**
     * Creates the "label" for a node. This is a string of HTML that defines a table with a heading at
     * the top and (in the case of {@link ImplementationNode}s) rows for each of the member fields.
     */
    protected String getNodeLabel(GraphvizNode node)
    {
        String cellborder = node.getStyle() == NodeStyle.INVISIBLE ? "1" : "0";

        StringBuilder html = new StringBuilder(256);
        html.append("<<table cellspacing=\"0\" cellpadding=\"5\" cellborder=\"")
                .append(cellborder)
                .append("\" border=\"0\"><tr><td align=\"left\" port=\"header\" bgcolor=\"")
                .append(node.getHeaderBackgroundColor())
                .append("\">");

        Collection<String> subtitles = node.getSubtitlesInternal();
        if (!subtitles.isEmpty()) {
            boolean hasSubtitleContent = subtitles.size() > 1;
            if (!hasSubtitleContent) {
                for (String s : subtitles) {
                    if (!s.isEmpty()) {
                        hasSubtitleContent = true;
                        break;
                    }
                }
            }
            if (hasSubtitleContent) {
                html.append("<font color=\"")
                        .append(node.getHeaderTextColor())
                        .append("\" point-size=\"10\">");
                boolean first = true;
                for (String s : subtitles) {
                    if (!first) {
                        html.append("<br align=\"left\"/>");
                    }
                    first = false;
                    html.append(s);
                }
                html.append("<br align=\"left\"/></font>");
            }
        }

        html.append("<font color=\"")
                .append(node.getHeaderTextColor())
                .append("\">")
                .append(htmlEscape(node.getTitle()))
                .append("<br align=\"left\"/></font></td></tr>");

        for (Map.Entry<String, String> field : node.getFieldsInternal().entrySet()) {
            html.append("<tr><td align=\"left\" port=\"")
                    .append(htmlEscape(field.getKey()))
                    .append("\">")
                    .append(htmlEscape(field.getValue()))
                    .append("</td></tr>");
        }

        html.append("</table>>");
        return html.toString();
    }

    protected void renderEdge(GraphvizEdge edge)
    {
        Map<String, String> attrs = getEdgeAttributes(edge);

        String tailId =
                getEdgeEndPoint(
                        nodes.get(edge.getTailNodeId()).getIdentifier(),
                        edge.getTailPortId(),
                        edge.getTailCompassPoint());

        String headId =
                getEdgeEndPoint(
                        nodes.get(edge.getHeadNodeId()).getIdentifier(),
                        edge.getHeadPortId(),
                        edge.getHeadCompassPoint());

        StringBuilder sb = new StringBuilder(128);
        sb.append(tailId).append(" -> ").append(headId).append(' ');
        appendAttrString(sb, attrs);
        out.println(sb);
    }

    protected Map<String, String> getEdgeAttributes(GraphvizEdge edge)
    {
        Map<String, String> attrs = HashMap.newHashMap(3);

        attrs.put("arrowhead", getArrowString(edge.getArrowHead()));
        attrs.put("arrowtail", getArrowString(edge.getArrowTail()));
        attrs.put("style", edge.getStyle().toString());

        return attrs;
    }

    private static void appendAttrString(StringBuilder sb, Map<String, String> attrs)
    {
        sb.append('[');
        boolean first = true;
        for (Entry<String, String> attr : attrs.entrySet()) {
            String value = attr.getValue();
            if (value != null) {
                if (!first) {
                    sb.append(", ");
                }
                first = false;
                sb.append(attr.getKey()).append('=').append(value);
            }
        }
        sb.append(']');
    }

    /**
     * Turns a {@link List} of {@link ArrowType}s into a {@link String} that represents combining
     * them. With Graphviz, that just means concatenating them.
     */
    protected String getArrowString(List<ArrowType> arrows)
    {
        int size = arrows.size();
        if (size == 0) {
            return "";
        }
        if (size == 1) {
            return arrows.get(0).toString();
        }
        StringBuilder sb = new StringBuilder(size * 8);
        for (int i = 0; i < size; i++) {
            sb.append(arrows.get(i));
        }
        return sb.toString();
    }

    protected String getEdgeEndPoint(String nodeId, String portId, CompassPoint compassPoint)
    {
        if (portId == null && compassPoint == null) {
            return nodeId;
        }
        if (compassPoint == null) {
            return nodeId + ":" + portId;
        }
        if (portId == null) {
            return nodeId + ":" + compassPoint;
        }
        return nodeId + ":" + portId + ":" + compassPoint;
    }

    protected String htmlEscape(String str)
    {
        int len = str.length();
        int first = -1;
        for (int i = 0; i < len; i++) {
            char c = str.charAt(i);
            if (c == '&' || c == '<' || c == '>') {
                first = i;
                break;
            }
        }
        if (first < 0) {
            return str;
        }
        StringBuilder sb = new StringBuilder(len + 16);
        sb.append(str, 0, first);
        for (int i = first; i < len; i++) {
            char c = str.charAt(i);
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    protected List<String> htmlEscape(List<String> elements)
    {
        List<String> escaped = new ArrayList<>(elements.size());
        for (String element : elements) {
            escaped.add(htmlEscape(element));
        }
        return escaped;
    }

    @Override
    protected void newInterfaceNode(InterfaceNode node)
    {
        // TODO(user): Show the Module on the graph, which comes from the
        // class name when source is a StackTraceElement.

        NodeId nodeId = node.getId();
        GraphvizNode gnode = new GraphvizNode(nodeId);
        gnode.setStyle(NodeStyle.DASHED);
        Key<?> key = nodeId.getKey();
        gnode.setTitle(nameFactory.getClassName(key));
        gnode.addSubtitle(0, nameFactory.getAnnotationName(key));
        addNode(gnode);
    }

    @Override
    protected void newImplementationNode(ImplementationNode node)
    {
        NodeId nodeId = node.getId();
        GraphvizNode gnode = new GraphvizNode(nodeId);
        gnode.setStyle(NodeStyle.SOLID);

        gnode.setHeaderBackgroundColor("#000000");
        gnode.setHeaderTextColor("#ffffff");
        gnode.setTitle(nameFactory.getClassName(nodeId.getKey()));

        for (Member member : node.getMembers()) {
            gnode.addField(portIdFactory.getPortId(member), nameFactory.getMemberName(member));
        }

        addNode(gnode);
    }

    @Override
    protected void newInstanceNode(InstanceNode node)
    {
        NodeId nodeId = node.getId();
        GraphvizNode gnode = new GraphvizNode(nodeId);
        gnode.setStyle(NodeStyle.SOLID);

        gnode.addSubtitle(0, nameFactory.getSourceName(node.getSource()));

        gnode.setHeaderBackgroundColor("#aaaaaa");
        gnode.setHeaderTextColor("#ffffff");
        gnode.setTitle(nameFactory.getInstanceName(node.getInstance()));

        for (Member member : node.getMembers()) {
            gnode.addField(portIdFactory.getPortId(member), nameFactory.getMemberName(member));
        }

        addNode(gnode);
    }

    @Override
    protected void newDependencyEdge(DependencyEdge edge)
    {
        GraphvizEdge gedge = new GraphvizEdge(edge.getFromId(), edge.getToId());
        InjectionPoint fromPoint = edge.getInjectionPoint();
        if (fromPoint == null) {
            gedge.setTailPortId("header");
        }
        else {
            gedge.setTailPortId(portIdFactory.getPortId(fromPoint.getMember()));
        }
        gedge.setArrowHead(GraphvizEdge.ARROW_NORMAL);
        gedge.setTailCompassPoint(CompassPoint.EAST);

        edges.add(gedge);
    }

    @Override
    protected void newBindingEdge(BindingEdge edge)
    {
        GraphvizEdge gedge = new GraphvizEdge(edge.getFromId(), edge.getToId());
        gedge.setStyle(EdgeStyle.DASHED);
        switch (edge.getType()) {
            case NORMAL -> gedge.setArrowHead(ARROW_NORMAL_OPEN);
            case PROVIDER -> gedge.setArrowHead(ARROW_PROVIDER);
            case CONVERTED_CONSTANT -> gedge.setArrowHead(ARROW_CONVERTED_CONSTANT);
        }

        edges.add(gedge);
    }

    private void addNode(GraphvizNode node)
    {
        node.setIdentifier("x" + nodes.size());
        nodes.put(node.getNodeId(), node);
    }
}
