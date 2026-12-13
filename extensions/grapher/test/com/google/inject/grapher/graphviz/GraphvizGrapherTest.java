/*
 * Copyright (C) 2026 Google Inc.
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

import com.google.common.collect.ImmutableSet;
import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.Inject;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.grapher.NodeId;
import com.google.inject.grapher.ShortNameFactory;
import org.junit.jupiter.api.Test;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Member;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link GraphvizGrapher}.
 */
public class GraphvizGrapherTest
{
    /**
     * The subtitle is rendered inside an HTML table label, so special characters have to be escaped
     * just like the title and the field names/values.
     */
    @Test
    public void testGetNodeLabelEscapesSubtitle()
    {
        GraphvizGrapher grapher = new GraphvizGrapher(new ShortNameFactory(), Member::getName);

        GraphvizNode node = new GraphvizNode(NodeId.newTypeId(Key.get(String.class)));
        node.setTitle("Thing");
        node.addSubtitle(0, "a<b> & c");
        node.setHeaderTextColor("#ffffff");

        String label = grapher.getNodeLabel(node);

        assertTrue(label.contains("a&lt;b&gt; &amp; c"));
        assertFalse(label.contains("a<b> & c"));
    }

    @Test
    public void testGraphDotOutput()
            throws Exception
    {
        Injector injector =
                Guice.createInjector(
                        new AbstractModule()
                        {
                            @Override
                            protected void configure()
                            {
                                bind(Service.class).to(ServiceImpl.class);
                                bind(Dependency.class);
                            }
                        });

        StringWriter out = new StringWriter();
        GraphvizGrapher grapher = new GraphvizGrapher(new ShortNameFactory(), Member::getName);
        grapher.setOut(new PrintWriter(out));
        grapher.graph(injector, ImmutableSet.of(Key.get(Service.class)));

        List<String> lines = Arrays.asList(out.toString().split("\\R"));
        assertEquals(8, lines.size());
        assertEquals("digraph injector {", lines.get(0));
        assertEquals("graph [rankdir=TB];", lines.get(1));
        // Node order comes from HashMap<NodeId, GraphvizNode>, so check the exact node lines as a
        // set while pinning each line's exact attribute order (margin, shape, style, label).
        Set<String> nodeLines = ImmutableSet.copyOf(lines.subList(2, 5));
        assertEquals(
                ImmutableSet.of(
                        "x0 [margin=\"0.02,0\", shape=box, style=dashed, label=<<table cellspacing=\"0\""
                                + " cellpadding=\"5\" cellborder=\"0\" border=\"0\"><tr><td align=\"left\""
                                + " port=\"header\" bgcolor=\"#ffffff\"><font"
                                + " color=\"#000000\">GraphvizGrapherTest$Service<br"
                                + " align=\"left\"/></font></td></tr></table>>]",
                        "x1 [margin=\"0.02,0\", shape=box, style=solid, label=<<table cellspacing=\"0\""
                                + " cellpadding=\"5\" cellborder=\"0\" border=\"0\"><tr><td align=\"left\""
                                + " port=\"header\" bgcolor=\"#000000\"><font"
                                + " color=\"#ffffff\">GraphvizGrapherTest$ServiceImpl<br"
                                + " align=\"left\"/></font></td></tr><tr><td align=\"left\""
                                + " port=\"com.google.inject.grapher.graphviz.GraphvizGrapherTest$ServiceImpl\">"
                                + "&lt;init&gt;</td></tr><tr><td align=\"left\""
                                + " port=\"dependency\">dependency</td></tr></table>>]",
                        "x2 [margin=\"0.02,0\", shape=box, style=solid, label=<<table cellspacing=\"0\""
                                + " cellpadding=\"5\" cellborder=\"0\" border=\"0\"><tr><td align=\"left\""
                                + " port=\"header\" bgcolor=\"#000000\"><font"
                                + " color=\"#ffffff\">GraphvizGrapherTest$Dependency<br"
                                + " align=\"left\"/></font></td></tr><tr><td align=\"left\""
                                + " port=\"com.google.inject.grapher.graphviz.GraphvizGrapherTest$Dependency\">"
                                + "&lt;init&gt;</td></tr></table>>]"),
                nodeLines);
        // Pin edge lines and exact edge attribute order (style, arrowhead, arrowtail).
        assertEquals(
                "x0 -> x1 [style=dashed, arrowhead=onormal, arrowtail=none]",
                lines.get(5));
        assertEquals(
                "x1:dependency:e -> x2 [style=solid, arrowhead=normal, arrowtail=none]",
                lines.get(6));
        assertEquals("}", lines.get(7));
    }

    private interface Service {}

    private static final class ServiceImpl
            implements Service
    {
        @Inject
        Dependency dependency;
    }

    private static final class Dependency {}
}
