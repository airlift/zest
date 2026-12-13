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
import com.google.inject.spi.DefaultBindingTargetVisitor;
import com.google.inject.spi.Dependency;
import com.google.inject.spi.HasDependencies;
import com.google.inject.spi.InjectionPoint;
import com.google.inject.spi.InstanceBinding;
import com.google.inject.spi.ProviderInstanceBinding;

import java.lang.reflect.Member;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * Default node creator.
 *
 * @author bojand@google.com (Bojan Djordjevic)
 */
final class DefaultNodeCreator
        implements NodeCreator
{
    @Override
    public Iterable<Node> getNodes(Iterable<Binding<?>> bindings)
    {
        List<Node> nodes =
                bindings instanceof Collection<?> c ? new ArrayList<>(c.size()) : new ArrayList<>();
        NodeVisitor visitor = new NodeVisitor(nodes);
        for (Binding<?> binding : bindings) {
            binding.acceptTargetVisitor(visitor);
        }
        return nodes;
    }

    /**
     * {@link BindingTargetVisitor} that adds nodes to the graph based on the visited {@link Binding}.
     */
    private static final class NodeVisitor
            extends DefaultBindingTargetVisitor<Object, Void>
    {
        private final List<Node> nodes;

        NodeVisitor(List<Node> nodes)
        {
            this.nodes = nodes;
        }

        /**
         * Returns a new interface node for the given {@link Binding}.
         */
        private InterfaceNode newInterfaceNode(Binding<?> binding)
        {
            return new InterfaceNode(NodeId.newTypeId(binding.getKey()), binding.getSource());
        }

        /**
         * Returns a new implementation node for the given binding.
         *
         * @param binding binding for the node to create
         * @param members members to add to the node
         * @return implementation node for the given binding
         */
        private ImplementationNode newImplementationNode(
                Binding<?> binding,
                Collection<Member> members)
        {
            return new ImplementationNode(
                    NodeId.newTypeId(binding.getKey()), binding.getSource(), members);
        }

        /**
         * Returns a new instance node for the given {@link Binding}.
         *
         * @param binding binding for the node to create
         * @param instance value of the instance
         * @return instance node for the given binding
         */
        private <T extends Binding<?> & HasDependencies> InstanceNode newInstanceNode(
                T binding,
                Object instance)
        {
            Set<Dependency<?>> dependencies = binding.getDependencies();
            List<Member> members = dependencies.isEmpty() ? List.of() : new ArrayList<>(dependencies.size());
            for (Dependency<?> dependency : dependencies) {
                InjectionPoint injectionPoint = dependency.getInjectionPoint();

                if (injectionPoint != null) {
                    members.add(injectionPoint.getMember());
                }
            }
            return new InstanceNode(
                    NodeId.newInstanceId(binding.getKey()), binding.getSource(), instance, members);
        }

        /**
         * Visitor for {@link ConstructorBinding}s. These are for classes that Guice will instantiate to
         * satisfy injection requests.
         */
        @Override
        public Void visit(ConstructorBinding<?> binding)
        {
            Set<InjectionPoint> injectableMembers = binding.getInjectableMembers();
            List<Member> members = new ArrayList<>(1 + injectableMembers.size());
            members.add(binding.getConstructor().getMember());
            for (InjectionPoint injectionPoint : injectableMembers) {
                members.add(injectionPoint.getMember());
            }

            nodes.add(newImplementationNode(binding, members));
            return null;
        }

        /**
         * Visitor for {@link InstanceBinding}. We render two nodes in this case: an interface node for
         * the binding's {@link Key}, and then an implementation node for the instance {@link Object}
         * itself.
         */
        @Override
        public Void visit(InstanceBinding<?> binding)
        {
            nodes.add(newInterfaceNode(binding));
            nodes.add(newInstanceNode(binding, binding.getInstance()));
            return null;
        }

        /**
         * Same as {@link #visit(InstanceBinding)}, but the binding edge is {@link
         * BindingEdgeType#PROVIDER}.
         */
        @Override
        public Void visit(ProviderInstanceBinding<?> binding)
        {
            nodes.add(newInterfaceNode(binding));
            nodes.add(newInstanceNode(binding, binding.getUserSuppliedProvider()));
            return null;
        }

        @Override
        public Void visitOther(Binding<?> binding)
        {
            nodes.add(newInterfaceNode(binding));
            return null;
        }
    }
}
