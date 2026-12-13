/*
 * Copyright (C) 2011 Google Inc.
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

package com.google.inject.grapher;

import com.google.inject.Binding;
import com.google.inject.spi.ConstructorBinding;
import com.google.inject.spi.ConvertedConstantBinding;
import com.google.inject.spi.DefaultBindingTargetVisitor;
import com.google.inject.spi.Dependency;
import com.google.inject.spi.HasDependencies;
import com.google.inject.spi.InstanceBinding;
import com.google.inject.spi.LinkedKeyBinding;
import com.google.inject.spi.ProviderBinding;
import com.google.inject.spi.ProviderInstanceBinding;
import com.google.inject.spi.ProviderKeyBinding;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Default edge creator.
 *
 * @author bojand@google.com (Bojan Djordjevic)
 */
final class DefaultEdgeCreator
        implements EdgeCreator
{
    @Override
    public Iterable<Edge> getEdges(Iterable<Binding<?>> bindings)
    {
        List<Edge> edges =
                bindings instanceof Collection<?> c ? new ArrayList<>(c.size() * 2) : new ArrayList<>();
        EdgeVisitor visitor = new EdgeVisitor(edges);
        for (Binding<?> binding : bindings) {
            binding.acceptTargetVisitor(visitor);
        }
        return edges;
    }

    /**
     * {@link BindingTargetVisitor} that adds edges to the graph based on the visited {@link Binding}.
     */
    private static final class EdgeVisitor
            extends DefaultBindingTargetVisitor<Object, Void>
    {
        private final List<Edge> edges;

        EdgeVisitor(List<Edge> edges)
        {
            this.edges = edges;
        }

        /**
         * Adds a dependency edge for each {@link Dependency} in the binding. These will be from the
         * given node ID to the {@link Dependency}'s {@link Key}.
         *
         * @param nodeId ID of the node that should be the tail of the dependency edges
         * @param binding {@link Binding} for the dependencies
         */
        private <T extends Binding<?> & HasDependencies> void addDependencyEdges(
                NodeId nodeId,
                T binding)
        {
            for (Dependency<?> dependency : binding.getDependencies()) {
                NodeId to = NodeId.newTypeId(dependency.getKey());
                edges.add(new DependencyEdge(nodeId, to, dependency.getInjectionPoint()));
            }
        }

        /**
         * Visitor for {@link ConstructorBinding}s. These are for classes that Guice will instantiate to
         * satisfy injection requests.
         */
        @Override
        public Void visit(ConstructorBinding<?> binding)
        {
            addDependencyEdges(NodeId.newTypeId(binding.getKey()), binding);
            return null;
        }

        /**
         * Visitor for {@link ConvertedConstantBinding}. The {@link Binding}'s {@link Key} will be of an
         * annotated primitive type, and the value of {@link ConvertedConstantBinding#getSourceKey()}
         * will be of a {@link String} with the same annotation.
         */
        @Override
        public Void visit(ConvertedConstantBinding<?> binding)
        {
            edges.add(
                    new BindingEdge(
                            NodeId.newTypeId(binding.getKey()),
                            NodeId.newTypeId(binding.getSourceKey()),
                            BindingEdge.Type.CONVERTED_CONSTANT));
            return null;
        }

        /**
         * Visitor for {@link InstanceBinding}. We then render any dependency edges that the instance
         * may have, which come either from {@link InjectionPoint}s (method and field) on the instance,
         * or on {@link Dependency}s the instance declares through the {@link HasDependencies}
         * interface.
         */
        @Override
        public Void visit(InstanceBinding<?> binding)
        {
            NodeId instanceId = NodeId.newInstanceId(binding.getKey());
            edges.add(
                    new BindingEdge(
                            NodeId.newTypeId(binding.getKey()),
                            instanceId,
                            BindingEdge.Type.NORMAL));
            addDependencyEdges(instanceId, binding);
            return null;
        }

        /**
         * Visitor for {@link LinkedKeyBinding}. This is the standard {@link Binding} you get from
         * binding an interface class to an implementation class. We draw a {@link BindingEdge} from the
         * interface node to the node of the implementing class.
         */
        @Override
        public Void visit(LinkedKeyBinding<?> binding)
        {
            edges.add(
                    new BindingEdge(
                            NodeId.newTypeId(binding.getKey()),
                            NodeId.newTypeId(binding.getLinkedKey()),
                            BindingEdge.Type.NORMAL));
            return null;
        }

        /**
         * Visitor for {@link ProviderBinding}. These {@link Binding}s arise from an {@link
         * InjectionPoint} for the {@link Provider} interface.
         */
        @Override
        public Void visit(ProviderBinding<?> binding)
        {
            edges.add(
                    new BindingEdge(
                            NodeId.newTypeId(binding.getKey()),
                            NodeId.newTypeId(binding.getProvidedKey()),
                            BindingEdge.Type.PROVIDER));
            return null;
        }

        /**
         * Same as {@link #visit(InstanceBinding)}, but the binding edge is {@link
         * BindingEdge.Type#PROVIDER}.
         */
        @Override
        public Void visit(ProviderInstanceBinding<?> binding)
        {
            NodeId instanceId = NodeId.newInstanceId(binding.getKey());
            edges.add(
                    new BindingEdge(
                            NodeId.newTypeId(binding.getKey()),
                            instanceId,
                            BindingEdge.Type.PROVIDER));
            addDependencyEdges(instanceId, binding);
            return null;
        }

        /**
         * Same as {@link #visit(LinkedKeyBinding)}, but the binding edge is {@link
         * BindingEdge.Type#PROVIDER}.
         */
        @Override
        public Void visit(ProviderKeyBinding<?> binding)
        {
            edges.add(
                    new BindingEdge(
                            NodeId.newTypeId(binding.getKey()),
                            NodeId.newTypeId(binding.getProviderKey()),
                            BindingEdge.Type.PROVIDER));
            return null;
        }

        @Override
        public Void visitOther(Binding<?> binding)
        {
            return null;
        }
    }
}
