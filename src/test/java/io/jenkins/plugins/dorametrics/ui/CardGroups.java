package io.jenkins.plugins.dorametrics.ui;

import org.htmlunit.html.DomElement;
import org.htmlunit.html.HtmlPage;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/** The DORA cards as a page groups them, each group a region named by the heading it holds. */
final class CardGroups {

    private CardGroups() {}

    /**
     * Each group in {@code row} as {@code heading: card, card}, once it is checked to be a section
     * named by a heading of {@code level} inside it.
     */
    static List<String> of(HtmlPage page, DomElement row, String level) {
        assertNotNull(row, "the row of DORA cards");
        List<String> groups = new ArrayList<>();
        for (DomElement group : row.getChildElements()) {
            assertEquals("section", group.getTagName(), group.asXml());
            DomElement heading = page.getElementById(group.getAttribute("aria-labelledby"));
            assertNotNull(heading, "a heading names the group: " + group.asXml());
            assertEquals(level, heading.getTagName(), heading.asXml());
            assertSame(group, heading.getParentNode(), "the heading sits in its group");
            List<String> cards = new ArrayList<>();
            for (Object title : group.getByXPath("./div[@class='jenkins-card']/div[@class='jenkins-card__title']")) {
                cards.add(((DomElement) title).getTextContent().trim());
            }
            groups.add(heading.getTextContent().trim() + ": " + String.join(", ", cards));
        }
        return groups;
    }
}
