/*
 * Copyright © 2024-2026 Lolaf.org
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.lolaf.staffix.bom;

import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.File;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The BOM manages the jars {@link ModulePathResolutionTest} checks, no more and no fewer. A jar tested but not
 * managed already fails the build for want of a version; this catches the other way round, a managed artifact
 * nobody checks, such as a misspelled or deleted one.
 */
class TestBom {

    @Test
    void managesExactlyTheTestedJars() throws Exception {
        Document pom = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(new File("pom.xml"));
        Element project = pom.getDocumentElement();

        assertThat(artifactIds(child(child(project, "dependencyManagement"), "dependencies")))
                .isEqualTo(artifactIds(child(project, "dependencies")))
                .hasSize(ModulePathResolutionTest.PUBLISHED_MODULES);
    }

    private static Set<String> artifactIds(Element dependencies) {
        Set<String> artifactIds = new TreeSet<>();
        NodeList list = dependencies.getElementsByTagName("dependency");
        for (int i = 0; i < list.getLength(); i++) {
            Element dependency = (Element) list.item(i);
            if (dependency.getElementsByTagName("classifier").getLength() == 0) {
                artifactIds.add(dependency.getElementsByTagName("artifactId").item(0).getTextContent());
            }
        }
        return artifactIds;
    }

    private static Element child(Element parent, String name) {
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element && node.getNodeName().equals(name)) {
                return (Element) node;
            }
        }
        throw new AssertionError("no <" + name + "> under <" + parent.getNodeName() + "> in pom.xml");
    }
}
