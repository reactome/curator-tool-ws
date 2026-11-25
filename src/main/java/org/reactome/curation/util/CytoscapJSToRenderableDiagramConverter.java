package org.reactome.curation.util;

import java.awt.Point;
import java.awt.Rectangle;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.gk.graphEditor.PathwayEditor;
import org.gk.pathwaylayout.PathwayDiagramGeneratorViaAT;
import org.gk.persistence.DiagramGKBReader;
import org.gk.persistence.DiagramGKBWriter;
import org.gk.render.FlowLine;
import org.gk.render.HyperEdge;
import org.gk.render.Node;
import org.gk.render.ProcessNode;
import org.gk.render.ReactionType;
import org.gk.render.Renderable;
import org.gk.render.RenderableCell;
import org.gk.render.RenderableChemical;
import org.gk.render.RenderableChemicalDrug;
import org.gk.render.RenderableCompartment;
import org.gk.render.RenderableComplex;
import org.gk.render.RenderableEntity;
import org.gk.render.RenderableEntitySet;
import org.gk.render.RenderableFeature;
import org.gk.render.RenderableGene;
import org.gk.render.RenderablePathway;
import org.gk.render.RenderableProtein;
import org.gk.render.RenderableProteinDrug;
import org.gk.render.RenderableRNA;
import org.gk.render.RenderableRNADrug;
import org.gk.render.RenderableReaction;
import org.gk.render.RenderableRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * This class is responsible for converting Cytoscape.js JSON representations of biological pathways to the Reactome Diagram XML format.
 */
@SuppressWarnings("unchecked")
@Component
public class CytoscapJSToRenderableDiagramConverter {

    private static final Logger logger = LoggerFactory.getLogger(CytoscapJSToRenderableDiagramConverter.class);
    // Use to check if two points are the same
    private static final double TOLERANCE = 1.5d;
    private Map<String, Long> compartmentNameToIdMap = null;
    // When a diagram is loaded into cytoscape-based angular diagram, it is scaled by 2 for some reason
    // See the code here: https://github.com/reactome/ngx-reactome-base/blob/7c8af600fb9ac56fd3681e6518124ff5e8d5afa4/projects/ngx-reactome-diagram/src/lib/services/diagram.service.ts#L25
    // Therefore, we need to reduce it
    private final double SCALE = 2.0d;
    // There is this pre-defined compartment offset for text label in compartments
    // https://github.com/reactome/ngx-reactome-base/blob/7c8af600fb9ac56fd3681e6518124ff5e8d5afa4/projects/ngx-reactome-diagram/src/lib/services/diagram.service.ts#L156
    private final int COMPARTMENT_SHIFT = 35;
    // In cytoscape coordinates (before SCALE); the diagram reaction box is 12 wide after scaling
    private static final int REACTION_STUB_LENGTH = 30;
    // Class of the point nodes the curator tool frontend creates when a reaction is expanded for
    // editing (see EDGE_POINT_CLASS in curator-tool-frontend). Their ids are "<reactionDbId>:<x>_<y>".
    private static final String EDGE_POINT_CLASS = "edge_point";
    // Absolute points of an edge collapsed from a chain through edge point nodes. Set by
    // collapseEdgePoints() and used by positionsFromRelativeToAbsolute().
    private static final String COLLAPSED_POINTS_KEY = "_collapsedPoints";
    // Class of the temporary compartment label node created in compartment editing mode (LABEL_CLASS in the frontend)
    private static final String COMPARTMENT_LABEL_CLASS = "label";
    
    @Autowired
    private ObjectMapper objectMapper;
    
    // Used to validate the pathway diagram to make sure connection is correct
    private DiagramGKBWriter diagramWriter;
    private DiagramGKBReader diagramReader;
    private PathwayEditor pathwayEditor;
    private PathwayDiagramGeneratorViaAT editorHelper;

    public CytoscapJSToRenderableDiagramConverter() {
        diagramWriter = new DiagramGKBWriter();
        diagramWriter.setNeedRegistryCheck(false);
        diagramWriter.setNeedDisplayName(true);
        diagramReader = new DiagramGKBReader();
        pathwayEditor = new PathwayEditor();
        editorHelper = new PathwayDiagramGeneratorViaAT();
    }
    
    public PathwayEditor getPathwayEditor() {
        return this.pathwayEditor;
    }
    
    public void setCompartmentNameToIdMap(Map<String, Long> map) {
        this.compartmentNameToIdMap = map;
    }
    
    public Map<String, Long> getCompartmentNameToIdMap() {
        return this.compartmentNameToIdMap;
    }
    
    public RenderablePathway convert(InputStream cyJsonInputStream, Long diagramDbId) throws Exception {
        if (this.compartmentNameToIdMap == null || this.compartmentNameToIdMap.isEmpty()) {
            throw new IllegalStateException("Compartment name to ID map is not set.");
        }
        if (objectMapper == null) {
            logger.info("ObjectMapper is not set via Spring. Creating a new one.");
            objectMapper = new ObjectMapper();
        }
        JsonNode root = objectMapper.readTree(cyJsonInputStream);
        return this.convert(root, diagramDbId);
    }
    
    public RenderablePathway convert(JsonNode cyJson, Long diagramDbId) throws Exception {
        if (this.compartmentNameToIdMap == null || this.compartmentNameToIdMap.isEmpty()) {
            throw new IllegalStateException("Compartment name to ID map is not set.");
        }
        RenderablePathway diagram = new RenderablePathway();
        diagram.setReactomeDiagramId(diagramDbId);
        diagram.setHideCompartmentInNode(true);
        convert(cyJson, diagram);
        diagram = validateDiagram(diagram);
        return diagram;
    }
    
    private void convert(JsonNode cytoscapeNode, RenderablePathway diagram) throws Exception {
        // Implement the logic to convert Cytoscape.js JSON nodes to RenderablePathway elements
        // Elements block has nodes + edges
        JsonNode elements = cytoscapeNode.path("elements");

        /* ---- Traverse Nodes ---- */
        JsonNode nodes = elements.path("nodes");
        // Keep reaction nodes for later use
        Map<Long, JsonNode> reactionIdToNode = new java.util.HashMap<>();
        // Keyed by the small internal cytoscape node id (not reactomeId) deliberately: the same
        // reactomeId can legitimately be drawn more than once in one diagram (e.g. ATP, to avoid
        // excessive edge-crossing), so only the internal id unambiguously identifies which drawn
        // occurrence a modification mark (handleModifications() below) belongs to.
        Map<Integer, Renderable> idToRenderable = new java.util.HashMap<>();
        // Positions of edge point nodes (bend points and input/output hubs) keyed by their ids
        Map<String, Point> edgePointToPosition = new HashMap<>();
        if (nodes.isArray()) {
            // Handle compartments in the second pass.
            Map<Integer, List<JsonNode>> id2Compartment = new java.util.HashMap<>();
            // Keep modifications for the second pass
            List<JsonNode> modifications = new ArrayList<>();
            for (JsonNode node : nodes) {
                JsonNode data = node.path("data");
                String id = data.path("id").asText();
                String reactomeId = data.path("reactomeId").asText("");
                String displayName = data.path("displayName").asText("");
                String classes = node.path("classes").asText("");
                
                // Edge point nodes also have the "reaction" class: check them first.
                if (Arrays.asList(classes.split("\\s+")).contains(EDGE_POINT_CLASS)) {
                    JsonNode position = node.path("position");
                    if (position.has("x") && position.has("y"))
                        edgePointToPosition.put(id, new Point((int) position.path("x").asDouble(),
                                                              (int) position.path("y").asDouble()));
                    else
                        logger.error("Edge point node {} has no position.", id);
                    continue;
                }
                // The following types of nodes are not handled for now
                if (classes.contains("reaction")) {
                    String reactionId = data.path("reactionId").asText("");
                    // Just store it for now
                    if (!reactomeId.isEmpty() && id != null && !id.isEmpty() && id.equals(reactionId)) {
                        reactionIdToNode.put(Long.parseLong(reactomeId), node);
                    }
                    else
                        logger.error("Cannot find Reactome id for reaction node id: " + id + ". Skipping it for now.");
                    continue; // Skip reactions for now
                }
                else if (classes.contains("Modification")) {
                    modifications.add(node);
                    continue; // Skip modifications for now
                }
                else if (classes.contains("Compartment")) {
                    Integer compartmentId = Integer.parseInt(id.split("-")[0]);
                    List<JsonNode> list = id2Compartment.get(compartmentId);
                    if (list == null) {
                        list = new ArrayList<>();
                        id2Compartment.put(compartmentId, list);
                    }
                    list.add(node);
                    continue;
                }

                Renderable renderable = createNode(classes, id);
                if (renderable == null) {
                    logger.warn("Unsupported node class: " + classes + " for node id: " + id);
                    continue;
                }

                renderable.setReactomeId(Long.parseLong(reactomeId));
                renderable.setID(Integer.parseInt(id));
                renderable.setDisplayName(displayName);
                idToRenderable.put(renderable.getID(), renderable);
                String label = data.path("label").asText("");
                String type = data.path("type").asText("");

                double x = node.path("position").path("x").asDouble();
                double y = node.path("position").path("y").asDouble();
                renderable.setPosition((int)x, (int)y);
                // Get width and height if available
                double width = data.path("width").asDouble();
                double height = data.path("height").asDouble();

                Rectangle bounds = new Rectangle((int)(x - width / 2), (int) (y - height / 2), (int)width, (int)height);
                ((Node)renderable).setBounds(bounds);

                logger.debug("Node: id=" + id + ", label=" + label + 
                        ", type=" + type + ", pos=(" + x + "," + y + ")");

                diagram.addComponent(renderable);
            }
            handleCompartments(id2Compartment, diagram, cytoscapeNode);
            handleModifications(modifications, idToRenderable);
        }

        /* ---- Traverse Edges ---- */
        JsonNode edges = elements.path("edges");
        Map<Long, List<JsonNode>> reactionIdToEdges = new java.util.HashMap<>();
        // Flowlines need to be handled differently since they don't have reactomeId
        List<JsonNode> flowLines = new ArrayList<>();
        // Assign edges to individual reactions for converting
        if (edges.isArray()) {
            for (JsonNode edge : edges) {
                JsonNode data = edge.path("data");
                String edgeType = data.path("edgeType").asText("");
                if (edgeType.equals("FlowLine")) {
                    flowLines.add(edge);
                    continue; // Skip flowlines for now
                }
                String id = data.path("id").asText();
                String reactomeId = data.path("reactomeId").asText("");
                if (reactomeId.isEmpty()) {
                    logger.warn("Edge without reactomeId. Treat it as FlowLine: " + id);
                    flowLines.add(edge);
                    continue; // Skip edges without reactomeId
                }
                Long reactionDbId = Long.parseLong(reactomeId);
                List<JsonNode> list = reactionIdToEdges.get(reactionDbId);
                if (list == null) {
                    list = new ArrayList<>();
                    reactionIdToEdges.put(reactionDbId, list);
                }   
                list.add(edge);
            }
        }
        // Make sure we have to register all nodes first
        RenderableRegistry.getRegistry().clear();
        RenderableRegistry.getRegistry().registerAll(diagram);
        // Need to reset nextId to avoid ID conflicts
        RenderableRegistry.getRegistry().resetNextIdFromPathway(diagram);
        // Now convert edges for each reaction
        for (Long reactionDbId : reactionIdToEdges.keySet()) {
            JsonNode reactionNode = reactionIdToNode.get(reactionDbId);
            if (reactionNode == null) {
                logger.error("Cannot find reaction node for reaction with dbId: " + reactionDbId + ". Skipping it.");
                continue;
            }
            List<JsonNode> edgesForReaction = reactionIdToEdges.get(reactionDbId);
            // One malformed reaction (e.g. edges to a missing hub node) should not fail the
            // whole diagram: the slicer would then fall back to the old diagram XML and lose
            // every other reaction drawn since.
            HyperEdge edge = null;
            try {
                edgesForReaction = collapseEdgePoints(edgesForReaction, reactionNode, edgePointToPosition, idToRenderable);
                edge = convertEdges(edgesForReaction, reactionNode, idToRenderable);
            }
            catch (Exception e) {
                logger.error("Failed to convert reaction " + reactionDbId + ". Skipping it.", e);
                RenderableRegistry.getRegistry().clear();
                RenderableRegistry.getRegistry().registerAll(diagram);
                continue;
            }
            if (edge == null) {
                // No input, output or position: there is nowhere to draw it
                logger.error("Reaction " + reactionDbId + " has no resolvable node or position. Skipping it.");
                RenderableRegistry.getRegistry().clear();
                RenderableRegistry.getRegistry().registerAll(diagram);
                continue;
            }
            diagram.addComponent(edge);
        }
        // Now handle flow lines
        for (JsonNode flowLine : flowLines) {
            FlowLine line = convertFlowLine(flowLine, idToRenderable);
            if (line != null)
                diagram.addComponent(line);
        }
        if (diagram == null || diagram.getComponents() == null || diagram.getComponents().isEmpty()) {
//            logger.warn("No components found in the diagram after conversion.");
            return; // Do nothing
        }
        scale(diagram);
    }
    
    private RenderablePathway validateDiagram(RenderablePathway diagram) throws Exception {
        String diagramXML = diagramWriter.generateXMLString(diagram);
        // Read it back so that we can validate it
        RenderablePathway rtn = diagramReader.openDiagram(diagramXML);
        pathwayEditor.setRenderable(rtn);
        editorHelper.paintOnImage(pathwayEditor);
        return rtn;
    }
    
    private void scale(RenderablePathway diagram) {
        for (Object r : diagram.getComponents()) {
            if (r instanceof Node) {
                Node node = (Node) r;
                scaleNode(node);
                if (r instanceof RenderableCompartment)
                    // Something special
                    scaleRectangle(((RenderableCompartment)node).getInsets());
            }
            else if (r instanceof HyperEdge) {
                HyperEdge edge = (HyperEdge) r;
                // Scale backbone points
                List<Point> backbone = edge.getBackbonePoints();
                scalePoints(backbone);
                List<List<Point>> inputPoints = edge.getInputPoints();
                scaleListOfPoints(inputPoints);
                List<List<Point>> outputPoints = edge.getOutputPoints();
                scaleListOfPoints(outputPoints);
                List<List<Point>> helperPoints = edge.getHelperPoints();
                scaleListOfPoints(helperPoints);
                List<List<Point>> activatorPoints = edge.getActivatorPoints();
                scaleListOfPoints(activatorPoints);
                List<List<Point>> inhibitorPoints = edge.getInhibitorPoints();
                scaleListOfPoints(inhibitorPoints);
            }
        }        
    }
    
    private void scaleRectangle(Rectangle rect) {
        if (rect == null)
            return;
        rect.x /= SCALE;
        rect.y /= SCALE;
        rect.width /= SCALE;
        rect.height /= SCALE;
    }
    
    private void scalePoint(Point point) {
        if (point == null)
            return;
        point.x /= SCALE;
        point.y /= SCALE;
    }

    private void scaleNode(Node node) {
        scalePoint(node.getPosition());
        scaleRectangle(node.getBounds());
        Rectangle rect = node.getTextBounds();
        if (rect == null)
            return;
        // There is a predefined offset in the type script code.
        if (node instanceof RenderableCompartment) {
            rect.x -= COMPARTMENT_SHIFT;
            rect.y -= COMPARTMENT_SHIFT;
        }
        scaleRectangle(rect);
    }

    private void scalePoints(List<Point> backbone) {
        if (backbone != null) {
            for (Point p : backbone) {
                scalePoint(p);
            }
        }
    }
    
    private void scaleListOfPoints(List<List<Point>> listOfPoints) {
        if (listOfPoints != null) {
            for (List<Point> points : listOfPoints)
                scalePoints(points);
        }
    }
    
    private Node createNode(String classes, String id) {
        Node renderable = null;
        // The frontend (ngx-reactome-diagram's nodeTypeMap) tags drug variants with a lowercase
        // "drug" class, not "Drug" - this used to check the wrong case and therefore never
        // matched, silently falling through to the generic Protein/Chemical branches below and
        // losing the drug distinction on every save.
        if (classes.contains("drug")) {
            if (classes.contains("Protein"))
                renderable = new RenderableProteinDrug();
            else if (classes.contains("RNA"))
                renderable = new RenderableRNADrug();
            else
                // Default for drug, e.g. ChemicalDrug.
                renderable = new RenderableChemicalDrug();
            return renderable;
        }
        if (classes.contains("Protein"))
            renderable = new RenderableProtein();
        else if (classes.contains("Gene"))
            renderable = new RenderableGene();
        else if (classes.contains("RNA"))
            renderable = new RenderableRNA();
        else if (classes.contains("EntitySet"))
            renderable = new RenderableEntitySet();
        else if (classes.contains("Molecule"))
            renderable = new RenderableChemical();
        else if (classes.contains("Cell"))
            renderable = new RenderableCell();
        else if (classes.contains("Complex")) {
            renderable = new RenderableComplex();
            ((RenderableComplex)renderable).hideComponents(true);
        }
        else if (classes.contains("Pathway"))
            renderable = new ProcessNode();
        else if (classes.contains("PhysicalEntity")) {
            renderable = new RenderableEntity(); // Default. Shouldn't be here usually!
            logger.warn("Using generic RenderableEntity for node id: " + id);
        }
        return renderable;
    }
    
    private void handleModifications(List<JsonNode> modifications, Map<Integer, Renderable> idToRenderable) {
        for (JsonNode modification : modifications) {
            Long modDbId = modification.path("data").path("reactomeId").asLong();
            // "nodeId" is the parent's small internal cytoscape node id, NOT its reactomeId -
            // deliberately, since the same reactomeId can legitimately be drawn more than once in
            // one diagram (e.g. ATP), and only the internal id unambiguously identifies which
            // drawn occurrence this modification belongs to. See
            // instance-converter.ts's createModificationNodes(), which sets this field alongside
            // the (separate, still reactomeId-based) nodeReactomeId field the diagram content
            // validator uses for its own database-identity checks.
            double x = modification.path("position").path("x").asDouble();
            double y = modification.path("position").path("y").asDouble();
            JsonNode nodeIdField = modification.path("data").path("nodeId");
            Renderable renderable = null;
            if (!nodeIdField.isMissingNode() && !nodeIdField.isNull())
                renderable = idToRenderable.get(nodeIdField.asInt());
            if (renderable == null) {
                // Older marks have no nodeId: the front end only started writing it later, and a
                // diagram saved before that keeps its marks without one (for example the three
                // phosphorylation marks on p-S14,S17,S18-MX2, 9962717, in "MX antiviral
                // response", 9958598). asInt() on the missing field gave 0, no node has id 0, so
                // every such mark was silently dropped on upload while the editor, which falls
                // back to nodeReactomeId, still showed it. Fall back the same way here.
                renderable = findNodeByReactomeId(modification.path("data").path("nodeReactomeId"),
                                                  x, y,
                                                  idToRenderable);
            }
            if (renderable == null) {
                logger.error("Cannot find node for modification with dbId: " + modDbId +
                             " and nodeId: " + nodeIdField.asText("") +
                             " (nodeReactomeId: " + modification.path("data").path("nodeReactomeId").asText("") + ")");
                continue;
            }
            if (!(renderable instanceof Node)) {
                logger.error("Modification with dbId: " + modDbId + " is attached to a non-Node Renderable with id: " + renderable.getID());
                continue;
            }
            // We will use RenderableFeature to represent modification
            RenderableFeature attachment = new RenderableFeature();
            String label = modification.path("data").path("displayName").asText("");
            attachment.setLabel(label);
            attachment.setReactomeId(modDbId);
            // Need to get relative position to the top-left corner of the node
            Node node = (Node) renderable;
            Rectangle nodeBounds = node.getBounds();
            double relativeX = (x - nodeBounds.x) / nodeBounds.width;
            double relativeY = (y - nodeBounds.y) / nodeBounds.height;
            attachment.setRelativePosition(relativeX, relativeY);
            
            node.addFeatureLocally(attachment);
        }
    }

    /**
     * The parent of a modification mark that has no nodeId, found by the parent's reactomeId
     * (nodeReactomeId). The same entity may be drawn more than once, and nodeReactomeId can't
     * tell those copies apart, so the copy whose center is nearest the mark is taken: a mark sits
     * on its own node's border.
     */
    private Node findNodeByReactomeId(JsonNode nodeReactomeIdField,
                                      double x,
                                      double y,
                                      Map<Integer, Renderable> idToRenderable) {
        if (nodeReactomeIdField.isMissingNode() || nodeReactomeIdField.isNull())
            return null;
        long nodeReactomeId = nodeReactomeIdField.asLong();
        Node nearest = null;
        double nearestDist = Double.MAX_VALUE;
        for (Renderable r : idToRenderable.values()) {
            if (!(r instanceof Node) || r.getReactomeId() == null || r.getReactomeId() != nodeReactomeId)
                continue;
            Rectangle bounds = ((Node) r).getBounds();
            if (bounds == null)
                continue;
            double dx = bounds.getCenterX() - x;
            double dy = bounds.getCenterY() - y;
            double dist = dx * dx + dy * dy;
            if (dist < nearestDist) {
                nearestDist = dist;
                nearest = (Node) r;
            }
        }
        return nearest;
    }
    
    private Point existPoint(Point p, Collection<Point> points) {
        for (Point point : points) {
            if (Math.abs(point.x - p.x) < TOLERANCE &&
                Math.abs(point.y - p.y) < TOLERANCE)
                return point;
        }
        return null;
    }

    
    /**
     * Flowline we need to handle backbone points only. This is just a simple edge.
     * @param flowLine
     * @param idToRenderable
     * @return
     */
    private FlowLine convertFlowLine(JsonNode flowLine,
                                     Map<Integer, Renderable> idToRenderable) {
        List<Point> points = positionsFromRelativeToAbsolute(flowLine, null, idToRenderable);
        if (points == null || points.size() == 0) {
            logger.error("Cannot convert flowline: " + flowLine);
            return null;
        }
        FlowLine line = new FlowLine();
        line.setBackbonePoints(points);
        // Need to add input and output
        Integer sourceId = flowLine.path("data").path("source").asInt();
        Integer targetId = flowLine.path("data").path("target").asInt();
        Renderable source = idToRenderable.get(sourceId);
        Renderable target = idToRenderable.get(targetId);
        if (source != null)
            line.addInput((Node)source);
        else
            logger.error("Cannot find source node for flowline with id: " + flowLine.path("data").path("id").asText());
        if (target != null)
            line.addOutput((Node)target);
        else
            logger.error("Cannot find target node for flowline with id: " + flowLine.path("data").path("id").asText());
        // Just ignore id since the id may not be an integer
//        line.setID(Integer.parseInt(flowLine.path("data").path("id").asText()));
        return line;
    }

    /**
     * Note: Some of the code is ported from TypeScript code: 
     * https://github.com/reactome/curator-tool-frontend/blob/3335aec5f28a4e2d12a690c5602e137212f9cfa6/
     * src/app/event-view/components/pathway-diagram/utils/pathway-diagram-utils.ts#L714
     * @param edges
     * @param reactionNode
     * @return
     */
    private HyperEdge convertEdges(List<JsonNode> edges,
                                   JsonNode reactionNode,
                                   Map<Integer, Renderable> idToRenderable) {
        // Build and initialize the HyperEdge
        HyperEdge hyperEdge = buildHyperEdge(reactionNode);

        // Classify edges by their role
        Map<String, List<JsonNode>> classifiedEdges = classifyEdges(edges);

        // Process different edge categories
        List<Point> backbonePoints = new ArrayList<>();

        processIOEdges(classifiedEdges.get("inputs"), true, hyperEdge, reactionNode, idToRenderable, backbonePoints);
        processIOEdges(classifiedEdges.get("outputs"), false, hyperEdge, reactionNode, idToRenderable, backbonePoints);
        processHelperEdges(classifiedEdges.get("activators"), "activator", hyperEdge, reactionNode, idToRenderable);
        processHelperEdges(classifiedEdges.get("catalysts"), "catalyst", hyperEdge, reactionNode, idToRenderable);
        processHelperEdges(classifiedEdges.get("inhibitors"), "inhibitor", hyperEdge, reactionNode, idToRenderable);

        if (!backbonePoints.isEmpty()) {
            padBackboneAroundPosition(backbonePoints, hyperEdge);
            hyperEdge.setBackbonePoints(backbonePoints);
        }
        else if (!buildStandaloneBackbone(hyperEdge, reactionNode))
            return null;

        return hyperEdge;
    }

    /**
     * A reaction with neither an input nor an output that can be resolved (e.g. drawn with only a catalyst,
     * or all its input/output edges point to missing nodes) gets no backbone from processIOEdges(). Draw it
     * as a short horizontal backbone at the reaction node's position, so that it stays visible in the
     * diagram and curators can see that something is wrong, instead of being dropped silently.
     * If the reaction node has no position, the centroid of its catalysts, activators and inhibitors is used.
     * @return false if there is no position to draw the reaction at.
     */
    private boolean buildStandaloneBackbone(HyperEdge hyperEdge, JsonNode reactionNode) {
        Point position = null;
        JsonNode positionNode = reactionNode.path("position");
        if (positionNode.has("x") && positionNode.has("y"))
            position = new Point((int) positionNode.path("x").asDouble(),
                                 (int) positionNode.path("y").asDouble());
        else {
            List<Object> regulators = new ArrayList<>();
            regulators.addAll(hyperEdge.getHelperNodes());
            regulators.addAll(hyperEdge.getActivatorNodes());
            regulators.addAll(hyperEdge.getInhibitorNodes());
            position = centroid(regulators);
        }
        if (position == null)
            return false;
        logger.error("Reaction {} has no resolvable input or output. Drawing it as a standalone reaction at ({}, {}).",
                     hyperEdge.getReactomeId(), position.x, position.y);
        List<Point> backbone = new ArrayList<>();
        backbone.add(new Point(position.x - REACTION_STUB_LENGTH, position.y));
        backbone.add(position);
        backbone.add(new Point(position.x + REACTION_STUB_LENGTH, position.y));
        hyperEdge.setPosition(position);
        hyperEdge.setBackbonePoints(backbone);
        return true;
    }

    /**
     * The diagram converter moves a reaction to the midpoint of a single-segment backbone, which happens when
     * the reaction has no inputs or no outputs (e.g. BlackBoxEvent). Add a short stub on the missing side so
     * the reaction position never sits at a backbone end.
     */
    private void padBackboneAroundPosition(List<Point> backbone, HyperEdge hyperEdge) {
        Point position = hyperEdge.getPosition();
        int index = backbone.indexOf(position);
        if (index < 0)
            return;
        if (index == 0) {
            Point awayFrom;
            if (backbone.size() > 1)
                awayFrom = backbone.get(1);
            else if (!hyperEdge.getOutputNodes().isEmpty())
                awayFrom = centroid(hyperEdge.getOutputNodes());
            else {
                Point inputCenter = centroid(hyperEdge.getInputNodes());
                awayFrom = inputCenter == null ? null :
                    new Point(2 * position.x - inputCenter.x, 2 * position.y - inputCenter.y);
            }
            backbone.add(0, createStub(position, awayFrom));
            index = 1;
        }
        if (index == backbone.size() - 1)
            backbone.add(createStub(position, backbone.get(index - 1)));
    }

    private Point centroid(List<?> nodes) {
        if (nodes == null || nodes.isEmpty())
            return null;
        double x = 0, y = 0;
        for (Object obj : nodes) {
            Point p = ((Node) obj).getPosition();
            x += p.x;
            y += p.y;
        }
        return new Point((int) Math.round(x / nodes.size()), (int) Math.round(y / nodes.size()));
    }

    private Point createStub(Point position, Point awayFrom) {
        double dx = awayFrom == null ? 0 : position.x - awayFrom.x;
        double dy = awayFrom == null ? 0 : position.y - awayFrom.y;
        double len = Math.sqrt(dx * dx + dy * dy);
        if (len == 0) {
            dx = -1;
            dy = 0;
            len = 1;
        }
        return new Point((int) Math.round(position.x + dx / len * REACTION_STUB_LENGTH),
                         (int) Math.round(position.y + dy / len * REACTION_STUB_LENGTH));
    }
    
    private HyperEdge buildHyperEdge(JsonNode reactionNode) {   
        HyperEdge hyperEdge = new RenderableReaction();
        hyperEdge.setReactomeId(reactionNode.path("data").path("reactomeId").asLong());
        RenderableRegistry.getRegistry().add(hyperEdge);
        
        // Need to set position based on the backbone points. No need to set it here.
        
        // The reaction type is one of the node's classes, e.g. "uncertain reaction". It is not always
        // the first one (e.g. "reaction uncertain" after the type is changed on the client), so check each.
        String classes = reactionNode.path("classes").asText("");
        for (String cls : classes.split(" ")) {
            String type = cls.trim().toUpperCase();
            if (type.isEmpty())
                continue;
            // Apparently something has been changed during transition
            if (type.equals("UNCERTAIN"))
                type = "UNCERTAIN_PROCESS";
            else if (type.equals("OMITTED"))
                type = "OMITTED_PROCESS";
            final String type1 = type;
            boolean exists = Arrays.stream(ReactionType.values()).anyMatch(t -> t.name().equals(type1));
            if (exists) {
                ((RenderableReaction) hyperEdge).setReactionType(ReactionType.valueOf(type));
                break;
            }
        }
        return hyperEdge;
    }
    
    private Map<String, List<JsonNode>> classifyEdges(List<JsonNode> edges) {
        Map<String, List<JsonNode>> map = new HashMap<>();
        map.put("inputs", new ArrayList<>());
        map.put("outputs", new ArrayList<>());
        map.put("catalysts", new ArrayList<>());
        map.put("inhibitors", new ArrayList<>());
        map.put("activators", new ArrayList<>());

        for (JsonNode edge : edges) {
            String cls = edge.path("classes").asText("");
            if (cls.contains("input") || cls.contains("consumption"))
                map.get("inputs").add(edge);
            else if (cls.contains("output") || cls.contains("production"))
                map.get("outputs").add(edge);
            else if (cls.contains("catalysis"))
                map.get("catalysts").add(edge);
            else if (cls.contains("negative-regulation"))
                map.get("inhibitors").add(edge);
            else if (cls.contains("positive-regulation"))
                map.get("activators").add(edge);
            else
                logger.warn("Unsupported edge class: {} for edge id: {}", cls, edge.path("data").path("id").asText());
        }

        return map;
    }
    
    private void processIOEdges(List<JsonNode> ioEdges,
                                boolean isInput,
                                HyperEdge hyperEdge,
                                JsonNode reactionNode,
                                Map<Integer, Renderable> idToRenderable,
                                List<Point> backbonePoints) {
        if (ioEdges == null || ioEdges.isEmpty()) return;

        // Drop edges whose points cannot be resolved, e.g. an edge pointing to a hub node
        // ("<dbId>_input") that does not exist in the JSON. Otherwise a null point list
        // gets into findSharedPoints() and throws NullPointerException, failing the whole diagram.
        // An edge without a known node is also dropped: it cannot be attached to the reaction.
        List<JsonNode> validEdges = new ArrayList<>();
        Map<JsonNode, List<Point>> edgeToPoints = new IdentityHashMap<>();
        for (JsonNode e : ioEdges) {
            Integer nodeId = e.path("data").path(isInput ? "source" : "target").asInt();
            List<Point> pts = positionsFromRelativeToAbsolute(e, reactionNode, idToRenderable);
            if (pts == null || pts.isEmpty() || !(idToRenderable.get(nodeId) instanceof Node)) {
                logger.error("Dropping {} edge {} of reaction {}: cannot resolve its node or points.",
                        isInput ? "input" : "output",
                        e.path("data").path("id").asText(),
                        hyperEdge.getReactomeId());
                continue;
            }
            validEdges.add(e);
            edgeToPoints.put(e, pts);
        }
        ioEdges = validEdges;
        if (ioEdges.isEmpty()) return;

        if (ioEdges.size() == 1) {
            JsonNode edge = ioEdges.get(0);
            Integer nodeId = edge.path("data").path(isInput ? "source" : "target").asInt();
            Renderable node = idToRenderable.get(nodeId);

            if (node != null) {
                Integer stoi = edge.path("data").path("stoichiometry").asInt(1);
                if (isInput) {
                    hyperEdge.addInput((Node) node);
                    if (stoi != 1 && hyperEdge instanceof RenderableReaction) {
                        ((RenderableReaction) hyperEdge).setInputStoichiometry((Node) node, stoi);
                    }
                }
                else {
                    hyperEdge.addOutput((Node) node);
                    if (stoi != 1 && hyperEdge instanceof RenderableReaction) {
                        ((RenderableReaction) hyperEdge).setOutputStoichiometry((Node) node, stoi);
                    }
                }
            } else {
                logger.error("Cannot find {} node for {} edge id: {}",
                        isInput ? "source" : "target",
                        isInput ? "input" : "output",
                        edge.path("data").path("id").asText());
                return;
            }

            List<Point> points = edgeToPoints.get(edge);
            if (points != null && !points.isEmpty()) {
                if (isInput) hyperEdge.setPosition(points.get(points.size() - 1));
                if (!isInput) {
                    // When no position is assigned, we are sure no inputs there. Therefore, we will use all points
                    if (isEdgePositionNotAssigned(hyperEdge))
                        hyperEdge.setPosition(points.get(0)); // Use the first point for the position
                    else // Otherwise, the position should be the last point of the inputs.
                        points = points.subList(1, points.size());
                }
                backbonePoints.addAll(points);
            }
        } 
        else {
            List<List<Point>> groupedPoints = new ArrayList<>();
            for (JsonNode e : ioEdges)
                groupedPoints.add(edgeToPoints.get(e));

            List<Point> sharedPoints = findSharedPoints(groupedPoints);
            if (!sharedPoints.isEmpty()) { // This should always be true
                if (isInput) {
                    hyperEdge.setPosition(sharedPoints.get(sharedPoints.size() - 1));
                    backbonePoints.addAll(sharedPoints);
                }
                else {
                    // sharedPoints.get(0) is the reaction position since all output edges start from it
                    if (isEdgePositionNotAssigned(hyperEdge)) {
                        hyperEdge.setPosition(sharedPoints.get(0));
                        backbonePoints.addAll(sharedPoints);
                    }
                    else
                        backbonePoints.addAll(sharedPoints.subList(1, sharedPoints.size()));
                }
                // Need to clean up groupedPoints to remove shared points
                for (List<Point> pts : groupedPoints) {
                    for (Iterator<Point> it = pts.iterator(); it.hasNext();) {
                        Point p = it.next();
                        if (existPoint(p, sharedPoints) != null)
                            it.remove();
                    }
                }
            }

            if (isInput) 
                hyperEdge.setInputPoints(groupedPoints);
            else {
                // Output points should be saved from output to reaction node
                for (List<Point> pts : groupedPoints) {
                    Collections.reverse(pts);
                }
                hyperEdge.setOutputPoints(groupedPoints);
            }

            for (JsonNode e : ioEdges) {
                Integer nodeId = e.path("data").path(isInput ? "source" : "target").asInt();
                Integer stoi = e.path("data").path("stoichiometry").asInt(1);
                Renderable node = idToRenderable.get(nodeId);
                if (node != null) {
                    if (isInput) {
                        hyperEdge.addInput((Node) node);
                        if (stoi != 1 && hyperEdge instanceof RenderableReaction) {
                            ((RenderableReaction) hyperEdge).setInputStoichiometry((Node) node, stoi);
                        }
                    }
                    else {
                        hyperEdge.addOutput((Node) node);
                        if (stoi != 1 && hyperEdge instanceof RenderableReaction) {
                            ((RenderableReaction) hyperEdge).setOutputStoichiometry((Node) node, stoi);
                        }
                    }
                } 
                else {
                    logger.error("Cannot find {} node for edge id: {}", isInput ? "source" : "target", e.path("data").path("id").asText());
                }
            }
        }
    }

    private boolean isEdgePositionNotAssigned(HyperEdge edge) {
        Point position = edge.getPosition();
        if (position == null) return true;
        if (position.getX() == 0 && position.getY() == 0) return true;
        return false;
    }
    
    private void processHelperEdges(List<JsonNode> edges,
                                    String type,
                                    HyperEdge hyperEdge,
                                    JsonNode reactionNode,
                                    Map<Integer, Renderable> idToRenderable) {
        if (edges == null || edges.isEmpty()) return;

        // Keep points and nodes aligned: only take edges with both a known source node and
        // resolvable points. Otherwise a null node is added to the reaction or the i-th points
        // list belongs to a different node.
        List<List<Point>> helperPoints = new ArrayList<>();
        List<Node> helperNodes = new ArrayList<>();
        for (JsonNode e : edges) {
            Renderable src = idToRenderable.get(e.path("data").path("source").asInt());
            List<Point> pts = positionsFromRelativeToAbsolute(e, reactionNode, idToRenderable);
            if (!(src instanceof Node) || pts == null || pts.size() < 2) {
                logger.error("Dropping {} edge {} of reaction {}: cannot resolve its source node or points.",
                        type,
                        e.path("data").path("id").asText(),
                        hyperEdge.getReactomeId());
                continue;
            }
            helperPoints.add(pts.subList(0, pts.size() - 1)); // skip last point
            helperNodes.add((Node) src);
        }
        if (helperNodes.isEmpty()) return;

        switch (type) {
            case "activator": 
                hyperEdge.setActivatorPoints(helperPoints);
                break;
            case "catalyst" :
                hyperEdge.setHelperPoints(helperPoints);
                break;
            case "inhibitor" :
                hyperEdge.setInhibitorPoints(helperPoints);
                break;
        }

        for (Node node : helperNodes) {
            switch (type) {
                case "activator" : 
                    hyperEdge.addActivator(node);
                    break;
                case "catalyst" : 
                    hyperEdge.addHelper(node);
                    break;
                case "inhibitor" : 
                    hyperEdge.addInhibitor(node);
                    break;
            }
        }
    }
    
    private List<Point> findSharedPoints(List<List<Point>> inputPoints) {
        Map<Point, Integer> countMap = new HashMap<>();
        for (List<Point> points : inputPoints) {
            for (Point p : points) {
                Point existing = existPoint(p, countMap.keySet());
                countMap.put(existing != null ? existing : p, countMap.getOrDefault(existing != null ? existing : p, 0) + 1);
            }
        }
        List<Point> shared = new ArrayList<>();
        List<Point> firstList = inputPoints.get(0);
        for (Point p : firstList) {
            Integer count = countMap.get(p);
            if (count != null && count == inputPoints.size())
                shared.add(p);
        }
        return shared;
    }
    

    /**
     * A reaction saved while expanded for editing in the curator tool is drawn through edge point nodes,
     * e.g. entity -> hub -> reaction, where the hub is shared by all inputs (or outputs). Collapse each such
     * chain into one edge between the entity and the reaction node that keeps the edge point positions
     * as its points, the same as the frontend does when the reaction is collapsed. The hub positions
     * then become the shared input/output points of the reaction backbone.
     * Edges without edge points are returned as they are. A chain that cannot be followed to the reaction
     * node is returned as it is, and dropped later with an error.
     */
    private List<JsonNode> collapseEdgePoints(List<JsonNode> edges,
                                              JsonNode reactionNode,
                                              Map<String, Point> edgePointToPosition,
                                              Map<Integer, Renderable> idToRenderable) {
        if (edgePointToPosition.isEmpty())
            return edges;
        String rxtNodeId = reactionNode.path("data").path("id").asText();
        List<JsonNode> rtn = new ArrayList<>();
        Map<String, List<JsonNode>> nodeToEdges = new HashMap<>();
        List<JsonNode> terminalEdges = new ArrayList<>();
        for (JsonNode e : edges) {
            String source = e.path("data").path("source").asText();
            String target = e.path("data").path("target").asText();
            boolean isSourcePoint = edgePointToPosition.containsKey(source);
            boolean isTargetPoint = edgePointToPosition.containsKey(target);
            if (!isSourcePoint && !isTargetPoint) {
                rtn.add(e);
                continue;
            }
            nodeToEdges.computeIfAbsent(source, k -> new ArrayList<>()).add(e);
            nodeToEdges.computeIfAbsent(target, k -> new ArrayList<>()).add(e);
            // An edge between an entity and an edge point is where a chain starts
            String end = isSourcePoint ? target : source;
            if (isSourcePoint != isTargetPoint && !end.equals(rxtNodeId))
                terminalEdges.add(e);
        }
        if (nodeToEdges.isEmpty())
            return edges;
        for (JsonNode terminal : terminalEdges) {
            JsonNode collapsed = collapseEdgeChain(terminal, reactionNode, rxtNodeId, nodeToEdges, edgePointToPosition, idToRenderable);
            if (collapsed == null) {
                logger.error("Cannot follow edge {} of reaction {} through edge points to the reaction node.",
                             terminal.path("data").path("id").asText(),
                             reactionNode.path("data").path("reactomeId").asText());
                rtn.add(terminal);
            }
            else
                rtn.add(collapsed);
        }
        return rtn;
    }

    private JsonNode collapseEdgeChain(JsonNode terminal,
                                       JsonNode reactionNode,
                                       String rxtNodeId,
                                       Map<String, List<JsonNode>> nodeToEdges,
                                       Map<String, Point> edgePointToPosition,
                                       Map<Integer, Renderable> idToRenderable) {
        if (!(terminal instanceof ObjectNode))
            return null;
        String source = terminal.path("data").path("source").asText();
        String target = terminal.path("data").path("target").asText();
        boolean isSourcePoint = edgePointToPosition.containsKey(source);
        String entityId = isSourcePoint ? target : source;
        String start = isSourcePoint ? source : target;
        // Breadth-first search from the entity through edge points only to the reaction node
        Map<String, String> parent = new HashMap<>();
        Map<String, JsonNode> viaEdge = new HashMap<>();
        parent.put(entityId, null);
        parent.put(start, entityId);
        viaEdge.put(start, terminal);
        Deque<String> queue = new ArrayDeque<>();
        queue.add(start);
        boolean found = false;
        while (!queue.isEmpty() && !found) {
            String current = queue.poll();
            for (JsonNode e : nodeToEdges.getOrDefault(current, Collections.emptyList())) {
                String eSource = e.path("data").path("source").asText();
                String next = eSource.equals(current) ? e.path("data").path("target").asText() : eSource;
                if (parent.containsKey(next))
                    continue;
                if (next.equals(rxtNodeId)) {
                    parent.put(next, current);
                    viaEdge.put(next, e);
                    found = true;
                    break;
                }
                if (edgePointToPosition.containsKey(next)) {
                    parent.put(next, current);
                    viaEdge.put(next, e);
                    queue.add(next);
                }
            }
        }
        if (!found)
            return null;
        Renderable entity = null;
        try {
            entity = idToRenderable.get(Integer.parseInt(entityId));
        }
        catch (NumberFormatException e) {
            // Handled below
        }
        JsonNode reactionPosition = reactionNode.path("position");
        if (entity == null || entity.getPosition() == null || !reactionPosition.has("x") || !reactionPosition.has("y"))
            return null;
        // Points from the reaction to the entity, and the classes of all edges in the chain
        List<Point> points = new ArrayList<>();
        Set<String> chainClasses = new LinkedHashSet<>();
        for (String nodeId = rxtNodeId; nodeId != null; nodeId = parent.get(nodeId)) {
            Point p;
            if (nodeId.equals(rxtNodeId))
                p = new Point((int) reactionPosition.path("x").asDouble(), (int) reactionPosition.path("y").asDouble());
            else if (nodeId.equals(entityId))
                p = new Point(entity.getPosition());
            else
                p = new Point(edgePointToPosition.get(nodeId));
            if (points.isEmpty() || !points.get(points.size() - 1).equals(p))
                points.add(p);
            JsonNode e = viaEdge.get(nodeId);
            if (e != null)
                chainClasses.addAll(Arrays.asList(e.path("classes").asText("").trim().split("\\s+")));
        }
        String roleClass = getChainRoleClass(terminal.path("data").path("role").asText(""), chainClasses);
        if (roleClass == null)
            return null;
        boolean isOutput = roleClass.equals("production");
        if (!isOutput)
            Collections.reverse(points); // From the entity to the reaction
        ObjectNode collapsed = ((ObjectNode) terminal).deepCopy();
        collapsed.put("classes", roleClass + " reaction");
        ObjectNode data = (ObjectNode) collapsed.path("data");
        data.put("id", data.path("id").asText() + "_collapsed");
        data.put("source", isOutput ? rxtNodeId : entityId);
        data.put("target", isOutput ? entityId : rxtNodeId);
        data.remove(Arrays.asList("distances", "weights", "sourceEndpoint", "targetEndpoint"));
        // The frontend keeps the stoichiometry on the segment next to the entity, i.e. the terminal edge.
        ArrayNode pointsNode = data.putArray(COLLAPSED_POINTS_KEY);
        for (Point p : points)
            pointsNode.addArray().add(p.x).add(p.y);
        return collapsed;
    }

    /**
     * Segments inside a chain are given the input classes by the frontend to hide their arrows, so use
     * the role recorded in the edge data first, then fall back to the classes with the same priority as
     * HyperEdge.getEdgeType() in the frontend.
     */
    private String getChainRoleClass(String role, Set<String> chainClasses) {
        switch (role) {
            case "input": return "consumption";
            case "output": return "production";
            case "catalystActivity": return "catalysis";
            case "regulatedBy":
                return chainClasses.contains("negative-regulation") ? "negative-regulation" : "positive-regulation";
        }
        for (String cls : new String[] {"positive-regulation", "negative-regulation", "catalysis", "production", "consumption"}) {
            if (chainClasses.contains(cls))
                return cls;
        }
        return null;
    }

    /**
     * Convert Cytoscape.js-style edge relative positions into absolute coordinates.
     */
    private List<Point> positionsFromRelativeToAbsolute(JsonNode edge, 
                                                       JsonNode reactionNode,
                                                       Map<Integer, Renderable> id2node) {
        JsonNode collapsedPoints = edge.path("data").path(COLLAPSED_POINTS_KEY);
        if (collapsedPoints.isArray()) {
            List<Point> points = new ArrayList<>();
            for (JsonNode p : collapsedPoints)
                points.add(new Point(p.path(0).asInt(), p.path(1).asInt()));
            return points;
        }
        
        // Get source and target nodes
        String sourceId = edge.path("data").path("source").asText();
        String targetId = edge.path("data").path("target").asText();
        
        // Get source and target positions
        String rxtNodeId = null;
        if (reactionNode != null)
            rxtNodeId = reactionNode.path("data").path("id").asText();
        
        Point sourcePos = null;
        if (rxtNodeId != null && sourceId.equals(rxtNodeId)) {
            double x = reactionNode.path("position").path("x").asDouble();
            double y = reactionNode.path("position").path("y").asDouble();
            sourcePos = new Point((int)x, (int)y);
        }
        else {
            try {
                Integer sourceNodeId = Integer.parseInt(sourceId);
                Renderable sourceNode = id2node.get(sourceNodeId);
                if (sourceNode != null)
                    sourcePos = new Point(sourceNode.getPosition());
                else
                    logger.error("Cannot find source node for edge with id: " + edge.path("data").path("id").asText());
            }
            catch (NumberFormatException e) { // This is a quick-dirty fix. Need to figure out the real issue later.
                logger.error("Invalid source node id: " + sourceId + " for edge with id: " + edge.path("data").path("id").asText());
            }
        }

        Point targetPos = null;
        if (rxtNodeId != null && targetId.equals(rxtNodeId)) {
            double x = reactionNode.path("position").path("x").asDouble();
            double y = reactionNode.path("position").path("y").asDouble();
            targetPos = new Point((int)x, (int)y);
        }
        else {
            try {
                Renderable targetNode = id2node.get(Integer.parseInt(targetId));
                if (targetNode != null)
                    targetPos = new Point(targetNode.getPosition());
                else
                    logger.error("Cannot find target node for edge with id: " + edge.path("data").path("id").asText());
            }
            catch (NumberFormatException e) { // This is a quick-dirty fix. Need to figure out the real issue later.
                logger.error("Invalid target node id: " + targetId + " for edge with id: " + edge.path("data").path("id").asText());
            }
        }
        
        if (sourcePos == null || targetPos == null)
            return null;
        
        List<Point> points = new ArrayList<>();
        points.add(sourcePos);
        points.add(targetPos);
        // Get distances
        String distancesStr = edge.path("data").path("distances").asText("");
        if (distancesStr == null || distancesStr.isEmpty())
            return points;

        String[] distancesTokens = distancesStr.split(" ");
        double[] distances = Arrays.stream(distancesTokens)
                .mapToDouble(Double::parseDouble)
                .toArray();

        // Get weights
        String weightsStr = edge.path("data").path("weights").asText("");
        if (weightsStr == null || weightsStr.isEmpty())
            return points;

        String[] weightsTokens = weightsStr.split(" ");
        double[] weights = Arrays.stream(weightsTokens)
                .mapToDouble(Double::parseDouble)
                .toArray();
        
        // Source coordinates
        double[] sourceEndpoint = parseDoubles(edge.path("data").path("sourceEndpoint").asText());
        sourcePos = new Point(
                (int)(sourcePos.x + sourceEndpoint[0]),
                (int)(sourcePos.y + sourceEndpoint[1])
                );

        // Target coordinates
        double[] targetEndpoint = parseDoubles(edge.path("data").path("targetEndpoint").asText());
        targetPos = new Point(
                (int)(targetPos.x + targetEndpoint[0]),
                (int)(targetPos.y + targetEndpoint[1])
                );

        List<Point> bendingPoints = relativeToAbsolute(sourcePos, targetPos, distances, weights);
        bendingPoints.add(0, sourcePos); // Add source at the beginning
        bendingPoints.add(targetPos); // Add target at the end
        return bendingPoints;
    }
    
    private double[] parseDoubles(String s) {
        String[] parts = s.trim().split("\\s+");
        double[] result = new double[parts.length];
        for (int i = 0; i < parts.length; i++)
            result[i] = Double.parseDouble(parts[i]);
        return result;
    }

    /**
     * Convert relative positions to absolute positions (reverse of absoluteToRelative()).
     */
    private List<Point> relativeToAbsolute(Point source,
                                           Point target,
                                           double[] distances,
                                           double[] weights) {
        double dx = target.x - source.x;
        double dy = target.y - source.y;

        // Edge vector (main)
        double[] mainVector = new double[] { dx, dy };

        // Perpendicular vector (normalized)
        double len = Math.sqrt(dx * dx + dy * dy);
        double[] orthoVector = new double[] { -dy / len, dx / len };

        // Transformation matrix
        double[][] transform = new double[][] {
            { mainVector[0], orthoVector[0] },
            { mainVector[1], orthoVector[1] }
        };

        List<Point> absolutePositions = new ArrayList<>();
        for (int i = 0; i < distances.length; i++) {
            double w = weights[i];
            double d = distances[i];

            // Multiply [w, d] by transform matrix
            double absX = w * transform[0][0] + d * transform[0][1] + source.x;
            double absY = w * transform[1][0] + d * transform[1][1] + source.y;

            absolutePositions.add(new Point((int)Math.round(absX), (int)Math.round(absY)));
        }

        return absolutePositions;
    }

    private void handleCompartments(Map<Integer, List<JsonNode>> id2Compartment,
                                    RenderablePathway diagram,
                                    JsonNode cytoscapeNode) throws Exception {
        List<RenderableCompartment> compartments = new ArrayList<>();
        for (Integer compartmentId : id2Compartment.keySet()) {
            List<JsonNode> nodes = id2Compartment.get(compartmentId);
            // Figure out which is inner and which is outer
            // Some compartment has only one single layer (i.e. compartments whose names end with "membrane"). 
            // In this case, we will just use the single node as the outer node and ignore the inner node.
//            if (nodes.size() != 2) {
//                logger.error("Compartment with id: " + compartmentId + " does not have exactly two nodes: " + nodes.size());
//                continue;
//            }
            JsonNode innerNode = null;
            JsonNode outerNode = null;
            // A diagram saved while compartments are in editing mode has a label node ("<id>-outer-label")
            // holding the compartment's name, and the outer node's displayName is blank
            // (see enableCompartmentEditing() in pathway-diagram-utils.ts of the frontend).
            JsonNode labelNode = null;
            for (JsonNode node : nodes) {
                String nodeId = node.path("data").path("id").asText();
                List<String> classes = Arrays.asList(node.path("classes").asText("").trim().split("\\s+"));
                if (classes.contains(COMPARTMENT_LABEL_CLASS) || nodeId.endsWith("-label"))
                    labelNode = node;
                else if (nodeId.contains("-inner"))
                    innerNode = node;
                else
                    outerNode = node;
            }
            if (outerNode == null) {
                logger.error("Cannot find the outer node for compartment with id: " + compartmentId + ". Skipping it.");
                continue;
            }
            // Handle outer first
            JsonNode data = outerNode.path("data");
            String displayName = data.path("displayName").asText();
            if (labelNode != null && displayName.isBlank())
                displayName = labelNode.path("data").path("displayName").asText();
            Long compartmentDbId = this.compartmentNameToIdMap.get(displayName);
            if (compartmentDbId == null) {
                logger.error("Skipping compartment with id: " + compartmentId + " and displayName: " + displayName);
                continue;
            }

            RenderableCompartment compartment = new RenderableCompartment();
            compartments.add(compartment);
            compartment.setReactomeId(compartmentDbId);
            compartment.setID(compartmentId);
            compartment.setDisplayName(displayName);

            double x = outerNode.path("position").path("x").asDouble();
            double y = outerNode.path("position").path("y").asDouble();
            compartment.setPosition((int)x, (int)y);
            // Get width and height if available
            double width = data.path("width").asDouble();
            double height = data.path("height").asDouble();

            Rectangle bounds = new Rectangle((int)(x - width / 2), (int) (y - height / 2), (int)width, (int)height);
            ((Node)compartment).setBounds(bounds);

            // Also need to set the label location
            // textX and textY are offsets to the bottom-right corner of the compartment
            // textX and textY are negative values and should not be scaled by zoom and pan
            double labelX = x + width / 2 + data.path("textX").asDouble();
            double labelY = y + height / 2 + data.path("textY").asDouble();
            if (labelNode != null) {
                // The label node may have been moved: use its position as assignLabelToCompartment() in the
                // frontend does. Its position is the center of the label.
                labelX = labelNode.path("position").path("x").asDouble() - labelNode.path("data").path("width").asDouble() / 2;
                labelY = labelNode.path("position").path("y").asDouble() - labelNode.path("data").path("height").asDouble() / 2 - 2;
            }
            compartment.setTextPosition((int)(labelX), (int)(labelY));

            // Calculate insets based on inner node
            if (innerNode != null) {
                double innerX = innerNode.path("position").path("x").asDouble();
                double innerY = innerNode.path("position").path("y").asDouble();
                double innerWidth = innerNode.path("data").path("width").asDouble();
                double innerHeight = innerNode.path("data").path("height").asDouble();
                Rectangle innerBounds = new Rectangle((int)(innerX - innerWidth / 2), (int) (innerY - innerHeight / 2), (int)innerWidth, (int)innerHeight);
                compartment.setInsets(innerBounds);
            }

            diagram.addComponent(compartment);
        }
        // Need to set compartment's components
        for (RenderableCompartment compartment : compartments) {
            for (Renderable r : (List<Renderable>)diagram.getComponents()) {
                if (compartment.isAssignable(r)) {
                    compartment.addComponent(r);
                }
            }
        }
    }
    
}
