package org.reactome.curation.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import org.gk.render.RenderablePathway;
import org.gk.render.RenderableReaction;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Regression tests for malformed Cytoscape JSON, e.g. the WNT diagram (3858498) that had edges
 * pointing to a missing hub node ("10006194_input") and failed with NullPointerException
 * during slicing.
 */
class CytoscapJSToRenderableDiagramConverterTest {

    @BeforeAll
    static void headless() {
        System.setProperty("java.awt.headless", "true");
    }

    private static String protein(int id, long reactomeId, int x, int y) {
        return "{\"data\":{\"id\":\"" + id + "\",\"reactomeId\":" + reactomeId +
               ",\"displayName\":\"P" + id + "\",\"width\":60,\"height\":30}," +
               "\"position\":{\"x\":" + x + ",\"y\":" + y + "},\"classes\":\"Protein\"}";
    }

    private static String reaction(long dbId, int x, int y) {
        return "{\"data\":{\"id\":\"reaction_" + dbId + "\",\"reactionId\":\"reaction_" + dbId +
               "\",\"reactomeId\":" + dbId + ",\"width\":20,\"height\":20}," +
               "\"position\":{\"x\":" + x + ",\"y\":" + y + "},\"classes\":\"reaction transition\"}";
    }

    private static String edge(String id, long reactionDbId, String source, String target, String cls) {
        return "{\"data\":{\"id\":\"" + id + "\",\"reactomeId\":" + reactionDbId +
               ",\"source\":\"" + source + "\",\"target\":\"" + target + "\"},\"classes\":\"" + cls + "\"}";
    }

    private RenderablePathway convert(String nodes, String edges) throws Exception {
        String json = "{\"elements\":{\"nodes\":[" + nodes + "],\"edges\":[" + edges + "]}}";
        JsonNode root = new ObjectMapper().readTree(json);
        CytoscapJSToRenderableDiagramConverter converter = new CytoscapJSToRenderableDiagramConverter();
        converter.setCompartmentNameToIdMap(Collections.singletonMap("cytosol", 70101L));
        return converter.convert(root, 1L);
    }

    private List<RenderableReaction> reactions(RenderablePathway diagram) {
        return ((List<?>) diagram.getComponents()).stream()
                .filter(RenderableReaction.class::isInstance)
                .map(RenderableReaction.class::cast)
                .collect(Collectors.toList());
    }

    @Test
    void dropsInputEdgeToMissingHubNode() throws Exception {
        String nodes = String.join(",",
                protein(1, 11L, 100, 100),
                protein(2, 12L, 100, 300),
                protein(3, 13L, 500, 200),
                reaction(100L, 300, 200));
        String edges = String.join(",",
                edge("e1", 100L, "1", "reaction_100", "input"),
                // The hub node "100_input" does not exist in the JSON
                edge("e2", 100L, "100_input", "reaction_100", "input"),
                edge("e3", 100L, "reaction_100", "3", "output"));
        RenderablePathway diagram = convert(nodes, edges);
        List<RenderableReaction> reactions = reactions(diagram);
        assertEquals(1, reactions.size());
        assertEquals(1, reactions.get(0).getInputNodes().size());
        assertEquals(1, reactions.get(0).getOutputNodes().size());
    }

    @Test
    void keepsReactionsWithoutInputsOrWithoutOutputs() throws Exception {
        String nodes = String.join(",",
                protein(1, 11L, 100, 100),
                protein(2, 12L, 500, 100),
                protein(3, 13L, 500, 300),
                reaction(100L, 300, 100),  // outputs only, e.g. BlackBoxEvent
                reaction(200L, 300, 300)); // inputs only
        String edges = String.join(",",
                edge("e1", 100L, "reaction_100", "2", "output"),
                edge("e2", 200L, "1", "reaction_200", "input"),
                edge("e3", 200L, "3", "reaction_200", "input"));
        RenderablePathway diagram = convert(nodes, edges);
        List<RenderableReaction> reactions = reactions(diagram);
        assertEquals(2, reactions.size());
        for (RenderableReaction r : reactions) {
            if (r.getReactomeId() == 100L) {
                assertEquals(0, r.getInputNodes().size());
                assertEquals(1, r.getOutputNodes().size());
            }
            else {
                assertEquals(2, r.getInputNodes().size());
                assertEquals(0, r.getOutputNodes().size());
            }
            // The stub from padBackboneAroundPosition() keeps the position off the backbone ends
            List<?> backbone = r.getBackbonePoints();
            int index = backbone.indexOf(r.getPosition());
            assertTrue(index > 0 && index < backbone.size() - 1,
                       "Reaction " + r.getReactomeId() + " position at backbone end: " + backbone);
        }
    }

    @Test
    void drawsReactionWithoutResolvableInputOrOutputAsStandalone() throws Exception {
        String nodes = String.join(",",
                protein(1, 11L, 100, 100),
                protein(2, 12L, 100, 300),
                protein(3, 13L, 500, 200),
                protein(4, 14L, 300, 500),
                reaction(100L, 300, 200),
                reaction(200L, 300, 400));
        String edges = String.join(",",
                edge("e1", 100L, "1", "reaction_100", "input"),
                edge("e2", 100L, "2", "reaction_100", "input"),
                edge("e3", 100L, "reaction_100", "3", "output"),
                // Reaction 200: every input/output edge points to missing hub nodes; only its catalyst is valid
                edge("e4", 200L, "200_input", "reaction_200", "input"),
                edge("e5", 200L, "200_input", "reaction_200", "input"),
                edge("e6", 200L, "reaction_200", "200_output", "output"),
                edge("e7", 200L, "4", "reaction_200", "catalysis"));
        RenderablePathway diagram = convert(nodes, edges);
        List<RenderableReaction> reactions = reactions(diagram);
        assertEquals(2, reactions.size());
        RenderableReaction r200 = reactions.stream().filter(r -> r.getReactomeId() == 200L).findFirst().get();
        assertEquals(0, r200.getInputNodes().size());
        assertEquals(0, r200.getOutputNodes().size());
        assertEquals(1, r200.getHelperNodes().size());
        // Drawn at the reaction node position (300, 400), scaled down by 2
        assertEquals(150, r200.getPosition().x);
        assertEquals(200, r200.getPosition().y);
        List<?> backbone = r200.getBackbonePoints();
        int index = backbone.indexOf(r200.getPosition());
        assertTrue(index > 0 && index < backbone.size() - 1, "Position at backbone end: " + backbone);
        RenderableReaction r100 = reactions.stream().filter(r -> r.getReactomeId() == 100L).findFirst().get();
        assertEquals(2, r100.getInputNodes().size());
    }

    @Test
    void skipsBareReactionWithNothingToDrawButKeepsOthers() throws Exception {
        String nodes = String.join(",",
                protein(1, 11L, 100, 100),
                protein(3, 13L, 500, 200),
                reaction(100L, 300, 200),
                // Bare reaction node: no position, like reaction_10006194 in WNT (3858498)
                "{\"data\":{\"id\":\"reaction_200\",\"reactionId\":\"reaction_200\",\"reactomeId\":200},\"classes\":\"reaction\"}");
        String edges = String.join(",",
                edge("e1", 100L, "1", "reaction_100", "input"),
                edge("e2", 100L, "reaction_100", "3", "output"),
                edge("e3", 200L, "200_input", "reaction_200", "input"),
                edge("e4", 200L, "reaction_200", "200_output", "output"));
        RenderablePathway diagram = convert(nodes, edges);
        List<RenderableReaction> reactions = reactions(diagram);
        assertEquals(1, reactions.size());
        assertEquals(100L, reactions.get(0).getReactomeId().longValue());
    }
}
