package org.reactome.curation.service;

import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.gk.model.ReactomeJavaConstants;
import org.reactome.curation.config.CuratorToolEnv;
import org.reactome.curation.model.*;
import org.reactome.curation.model.CurationAttribute.DefiningAttributeValue;
import org.reactome.curation.model.CurationAttribute.DefiningType;
import org.reactome.curation.repository.CurationFileRepository;
import org.reactome.curation.repository.CurationRepository;
//import org.reactome.server.graph.aop.LazyFetchAspect;
import org.reactome.curation.service.autofill.ChEBIAttributeAutoFiller;
import org.reactome.curation.service.autofill.LiteratureReferenceAttributeAutoFiller;
import org.reactome.curation.service.autofill.ExternalOntologyAutoFiller;
import org.reactome.curation.service.autofill.ReferenceGeneProductAutoFiller;
import org.reactome.curation.util.CuratorToolWSUtils;
import org.reactome.server.graph.domain.model.*;
import org.reactome.server.graph.repository.AdvancedDatabaseObjectRepository;
import org.reactome.server.graph.service.helper.AttributeClass;
import org.reactome.server.graph.service.helper.AttributeProperties;
import org.reactome.server.graph.service.helper.StoichiometryObject;
import org.reactome.server.graph.service.util.DatabaseObjectUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.Data;

@Data
@Service
//@NoArgsConstructor
//@EnableScheduling
//@EnableAsync
//@EntityScan({"org.reactome.server.graph.domain.model"})
//@EnableNeo4jRepositories({"org.reactome.server.graph.repository", "org.reactome.curation.repository"})
@SuppressWarnings("unchecked")
public class CurationService {
    private static final Logger logger = LoggerFactory.getLogger(CurationService.class);
    
    private Map<String, List<CurationAttribute>> clsName2Attributes;
    // A map for quick search
    private Map<String, Map<String, CurationAttribute>> clsName2attName2Attribute;
    // Cache the class tree for quick service
    private SimpleSchemaClass schemaClassTree;

    
    // For queries
    @Autowired
    private AdvancedDatabaseObjectRepository objectRepository;
    // To get the class attributes
//    @Autowired
//    private DatabaseObjectUtils databaseObjectUtils;
    @Autowired
    private CurationRepository curationRepository;
    // For file-based repository
    @Autowired
    private CurationFileRepository fileRepository;
    @Autowired
    private CuratorToolEnv toolEnv;
    
    // Helper with auto filling literature reference
    @Autowired
    private LiteratureReferenceAttributeAutoFiller lrFiller;
    // Helper with auto filling PsiMOD instances from OLS
    @Autowired
    @Qualifier("externalOntologyAutoFiller")
    private ExternalOntologyAutoFiller externalOntologyAutoFiller;
    // Helper with auto filling ChEBI ReferenceMolecule instances from OLS
    @Autowired
    private ChEBIAttributeAutoFiller chebiFiller;
    // Helper with auto filling UniProt-backed reference sequence instances
    @Autowired
    private ReferenceGeneProductAutoFiller rpsFiller;

    
    public CurationService() {
        // Load clsName2Attributes to avoid any thread issue: clsName2Attributes
        // may be loaded multiple times unnecessarily.
        try {
            logger.info("Loading clsName2Attributes...");
            clsName2Attributes = loadClsName2Attributes();
            // TODO: Eliminate this hack to get round class name changes between curation and web schemas
            clsName2Attributes.put("ReactionLikeEvent", clsName2Attributes.get("ReactionlikeEvent"));
            clsName2attName2Attribute = initMapForClassDefinitions(clsName2Attributes);
            logger.info("Done loading.");
        }
        catch(Exception e) {
            logger.info("Cannot load clsName2Attributes: " + e.getMessage(), e);
        }
    }
    
    private Map<String, Map<String, CurationAttribute>> initMapForClassDefinitions(Map<String, List<CurationAttribute>> clsName2Attributes) {
        Map<String, Map<String, CurationAttribute>> clsName2attName2Att = new HashMap<>();
        for (String clsName : clsName2Attributes.keySet()) {
            List<CurationAttribute> attributes = clsName2Attributes.get(clsName);
            Map<String, CurationAttribute> attName2Att = attributes.stream()
                    .collect(Collectors.toMap(CurationAttribute::getName, Function.identity()));
            clsName2attName2Att.put(clsName, attName2Att);
        }
        return clsName2attName2Att;
    }
    
    public boolean existsById(Long dbId) {
        return this.curationRepository.existsById(dbId);
    }

    public boolean isInstanceEditStored(Long dbId) {
        return this.curationRepository.isInstanceEditStored(dbId);
    }
    
    public DatabaseObject findById(Long dbId) {
       return objectRepository.findById(dbId, 1);
    }

    /**
     * Fast, OGM-free alternative to findById() for the single-instance display/edit load -
     * see CurationRepository.findInstanceFast() for why this is needed (ATP/ADP/Homo sapiens
     * hang the OGM path). Returns null on anything unexpected (unknown class, no schema
     * attributes, etc.) so the caller can fall back to the proven-correct
     * findById()+DatabaseObjectInstanceConverter.convert() path - this must never make an
     * instance less loadable than before, only faster for the common case.
     */
    /**
     * Batch version of findInstanceFast(Long): one query for the schema classes of all dbIds, then one query per
     * schema class. Used by the slicing tool, which otherwise needs two round trips per instance. Returns what it
     * could load; for a dbId missing from the result (unknown class, no schema attributes, an error), the caller
     * should fall back to the single-instance load, exactly as for findInstanceFast(Long).
     *
     * @return dbId -> instance
     */
    public Map<Long, SimpleInstance> findInstancesFast(Collection<Long> dbIds) {
        Map<Long, SimpleInstance> rtn = new HashMap<>();
        if (dbIds == null || dbIds.isEmpty())
            return rtn;
        Map<String, List<Long>> class2ids = new HashMap<>();
        try {
            curationRepository.fetchSchemaClasses(new ArrayList<>(dbIds))
                              .forEach((dbId, cls) -> class2ids.computeIfAbsent(cls, k -> new ArrayList<>()).add(dbId));
        }
        catch (Exception e) {
            logger.warn("findInstancesFast: cannot fetch schema classes: " + e.getMessage());
            return rtn;
        }
        for (Map.Entry<String, List<Long>> entry : class2ids.entrySet()) {
            try {
                List<CurationAttribute> attributes = getAttributes(entry.getKey());
                if (attributes.isEmpty())
                    continue;
                rtn.putAll(curationRepository.findInstancesFast(entry.getValue(), entry.getKey(), attributes));
            }
            catch (Exception e) {
                logger.warn("findInstancesFast failed for " + entry.getValue().size() + " " + entry.getKey() +
                            " instances: " + e.getMessage());
            }
        }
        return rtn;
    }

    public SimpleInstance findInstanceFast(Long dbId) {
        try {
            Map<Long, String> id2class = curationRepository.fetchSchemaClasses(List.of(dbId));
            String className = id2class.get(dbId);
            if (className == null)
                return null; // No such node; let the caller's findById() report NotFound
            List<CurationAttribute> attributes = getAttributes(className);
            if (attributes.isEmpty())
                return null;
            return curationRepository.findInstanceFast(dbId, className, attributes);
        }
        catch (Exception e) {
            logger.warn("findInstanceFast failed for dbId " + dbId + ", falling back to full load: " + e.getMessage());
            return null;
        }
    }

    public DatabaseObject commit(DatabaseObject obj) throws Exception {
        return curationRepository.commit(obj);
    }
    
    public DatabaseObject commitNewInstanceInShell(DatabaseObject obj) throws Exception {
        return curationRepository.storeShell(obj);
    }
    
    public List<CurationAttribute> getAttributes(String clsName) throws Exception {
        if (clsName2Attributes == null) {
            logger.error("clsName2Attributes is not initialized.");
            return Collections.EMPTY_LIST; // Just in case
        }
        List<CurationAttribute> attributes = clsName2Attributes.get(clsName);
        if (attributes == null)
            return Collections.EMPTY_LIST;
        CurationAttribute any = attributes.stream().findAny().get();
        if (any.getProperties() != null)
            return attributes; // Loaded
        // Need to load attributes if needed
        Set<AttributeProperties> properties = DatabaseObjectUtils.getAttributeTable(clsName);
        // For quick assignment
        Map<String, AttributeProperties> name2prop = new HashMap<>();
        // Cannot use streams.toMap() as the previous code due to potential method overloading issue.
        // e.g the new Person class definition. The modified property may be defined two times, therefore
        // two entries in properties, which use objects.
        for (AttributeProperties prop : properties) {
            String propName = prop.getName();
            if (propName.equals("rNAMarker")) {
                propName = "RNAMarker";
                prop.setName(propName);
            }
            // UpdateTracker.updatedInstance is typed as List<Trackable> in the domain model,
            // but Trackable is a Java interface with no direct front-end representation.
            // Event and PhysicalEntity are the only two classes implementing it, so expose
            // those directly instead of the interface.
            if (clsName.equals("UpdateTracker") && propName.equals("updatedInstance")) {
                prop.getAttributeClasses().clear();
                prop.addAttributeClass(Event.class);
                prop.addAttributeClass(PhysicalEntity.class);
            }
            name2prop.put(propName, prop);
        }
        attributes.forEach(att -> att.setProperties(name2prop.get(att.getName())));
        return attributes;
    }
    
    private Map<String, List<CurationAttribute>> loadClsName2Attributes() throws Exception {
        // There is no need to add "resources" before the file name even though this file is placed inside
        // the resources folder. Spring should figure it out.
        InputStream is = getClass().getClassLoader().getResourceAsStream("curation_schema_attributes.json");
        ObjectMapper mapper = new ObjectMapper();
        TypeReference<HashMap<String, List<CurationAttribute>>> typeRef = new TypeReference<>(){};
        return mapper.readValue(is, typeRef);
    }

    /**
     * Update an attribute value for the passed DatabaseObject. The DatabaseObject should have
     * updated value already. 
     * @param o
     * @param attName
     * @return
     * @throws NoSuchMethodException
     */
    //TODO: Consider moving this method to some repository. 
    public boolean update(DatabaseObject o,
                          String attName) throws Exception {
        DatabaseObject saved = findById(o.getDbId());
        if (saved == null) {
            logger.error("Updated an object that doesn't exist. dbId: " + o.getDbId());
            throw new IllegalArgumentException(o + " doesn't exist.");
        }

        // TODO: move to a string utility class
        // Find method called set{AttName} (e.g. setHasEvent, or setText, setName)
        Class<?> classOfObject = o.getClass();
        String attributeName = attName.substring(0, 1).toUpperCase() + attName.substring(1);
        Method setMethod = classOfObject.getMethod("set" + attributeName, List.class);
        Method getMethod = classOfObject.getMethod("get" + attributeName);
        Object value = getMethod.invoke(o);
        if(isRelationship(o, attName)){
            Collection<?> relationships = (Collection<?>) value; // check if extends collection
            for(Object relationship : relationships){
                // Use references for physical entities, value may need to be queried
                DatabaseObject relationshipObject = (DatabaseObject) relationship;
                Long dbId = relationshipObject.getDbId();
                if(dbId == null){
                    // call save function with mint dbId logic called there
                }
            }
        }
        setMethod.invoke(saved, value);
        curationRepository.store(saved);
        return true;
    }

    private boolean isRelationship(Object o, String attName) {
        if (clsName2attName2Attribute == null) {
            logger.error("clsName2attName2Attribute is not initialized.");
            throw new IllegalStateException("clsName2attName2Attribute is not initialized.");
        }
        Map<String, CurationAttribute> attName2Att = clsName2attName2Attribute.get(o.getClass().getSimpleName());
        if (attName2Att == null || !attName2Att.keySet().contains(attName))
            throw new IllegalArgumentException(attName + " is not defined in " + o.getClass().getCanonicalName());
        CurationAttribute att = attName2Att.get(attName);
        List<AttributeClass> attClasses = att.getProperties().getAttributeClasses();
        AttributeClass attCls = attClasses.stream().findAny().get();
        return attCls.isValueTypeDatabaseObject();
    }
    
    public boolean isInstanceType(String clsName, String attName) throws Exception {
        // Have to call this method first to make sure all attributes have been loaded.
        // In the server env, there should be no performance penality since the map
        // should be loaded anyway
        this.getAttributes(clsName);
        Map<String, CurationAttribute> attName2Att = clsName2attName2Attribute.get(clsName);
        if (attName2Att == null || !attName2Att.keySet().contains(attName))
            throw new IllegalArgumentException(attName + " is not defined in " + clsName);
        CurationAttribute att = attName2Att.get(attName);
        AttributeProperties attProps = att.getProperties();
        List<AttributeClass> attClses = attProps.getAttributeClasses();
        for (AttributeClass attCls : attClses) {
            if (attCls.isValueTypeDatabaseObject())
                return true; // We will not mixed two types of attributes together
        }
        return false;
    }

    /**
     * Returns true when the named attribute is a list of primitive values (e.g. geneName: List&lt;String&gt;).
     * Such properties are stored as Neo4j StringArray / LongArray etc., so Cypher must use ANY()
     * rather than toString() to search them.
     */
    public boolean isListType(String clsName, String attName) throws Exception {
        this.getAttributes(clsName);
        Map<String, CurationAttribute> attName2Att = clsName2attName2Attribute.get(clsName);
        if (attName2Att == null || !attName2Att.containsKey(attName))
            throw new IllegalArgumentException(attName + " is not defined in " + clsName);
        CurationAttribute att = attName2Att.get(attName);
        AttributeProperties attProps = att.getProperties();
        // Cardinality "+" means List<T>; "1" means a single value
        if (!"+".equals(attProps.getCardinality()))
            return false;
        // It is a list — but only primitive lists need ANY(); instance lists are handled as relationships
        for (AttributeClass attCls : attProps.getAttributeClasses()) {
            if (attCls.isValueTypeDatabaseObject())
                return false;
        }
        return true;
    }
    
    public SimpleSchemaClass loadSchemaClassTree() throws Exception {
        if (schemaClassTree == null) {
            // Load it 
            InputStream is = getClass().getClassLoader().getResourceAsStream("schema_classes_tree.json");
            ObjectMapper mapper = new ObjectMapper();
            schemaClassTree = mapper.readValue(is, SimpleSchemaClass.class);
        }
        // In the editing env, the numbers of instances may change even for the same session
        // Therefore, this needs to be refreshed for each call.
        countInstances(schemaClassTree);
        return schemaClassTree;
    }
    
    /**
     * Automatically fill the attributes of a LiteratureReference instance based on its PMID.
     * @param instance the LiteratureReference SimpleInstance to populate
     * @return the same instance with attributes filled from PubMed
     * @throws Exception if PubMed fetch or parsing fails
     */
    public SimpleInstance fillLiteratureReference(SimpleInstance instance) throws Exception {
        if (!instance.getSchemaClassName().equals(ReactomeJavaConstants.LiteratureReference))
            throw new IllegalArgumentException("The passed instance is not a LiteratureReference.");
        lrFiller.process(instance);
        return instance;
    }



    /**
     * Automatically fill the attributes of a UniProt-backed reference sequence instance
     * (e.g. ReferenceGeneProduct, ReferencePeptideSequence, ReferenceRNASequence)
     * based on its UniProt identifier.
     *
     * @param instance the reference sequence SimpleInstance to populate
     * @return the same instance with attributes filled from UniProt
     * @throws Exception if the UniProt fetch or parsing fails
     */
    public SimpleInstance fillReferenceSequence(SimpleInstance instance) throws Exception {
        String cls = instance.getSchemaClassName();
        if (cls == null)
            throw new IllegalArgumentException("The passed instance has no schema class name.");
        // Accept the standard UniProt-backed schema classes
        if (!cls.equals(ReactomeJavaConstants.ReferenceGeneProduct) &&
            !cls.equals(ReactomeJavaConstants.ReferencePeptideSequence) &&
            !cls.equals(ReactomeJavaConstants.ReferenceRNASequence) &&
            !cls.equals(ReactomeJavaConstants.ReferenceIsoform))
            throw new IllegalArgumentException("The passed instance (" + cls + ") is not a supported reference sequence type.");
        rpsFiller.process(instance);
        return instance;
    }

    /**
     * Automatically fill attributes of a PsiMOD instance based on its ontology identifier.
     *
     * @param instance the PsiMOD SimpleInstance to populate
     * @return the same instance with PsiMOD data applied
     * @throws Exception if ontology fetch or parsing fails
     */
    public SimpleInstance fillExternalOntology(SimpleInstance instance) throws Exception {
        externalOntologyAutoFiller.process(instance);
        return instance;
    }

    /**
     * Automatically fill attributes of a ReferenceMolecule instance based on its ChEBI identifier.
     *
     * @param instance the ReferenceMolecule SimpleInstance to populate
     * @return the same instance with ChEBI data applied
     * @throws Exception if ontology fetch or parsing fails
     */
    public SimpleInstance fillChEBI(SimpleInstance instance) throws Exception {
        chebiFiller.process(instance);
        return instance;
    }

    /**
     * A helper method to count instances for each class and then add to its respective 
     * class object.
     * @param cls the root class, i.e., DatabaseObject.
     * @throws Exception
     */
    private void countInstances(SimpleSchemaClass cls) {
        Integer count = countInstances(cls.getName(), null);
        cls.setCount(count);
        if (cls.getChildren() == null || cls.getChildren().size() == 0)
            return;
        for (SimpleSchemaClass child : cls.getChildren())
            countInstances(child);
    }
    
    public Integer countInstances(String clsName, 
                                  String query) {
        return curationRepository.countInstances(clsName, query);
    }
    
    public SimpleInstance fetchPathwayDiagramForPathway(Long pathwayId) {
        return curationRepository.fetchPathwayDiagramForPathway(pathwayId);
    }
    
    public InstanceList listInstances(String className,
                                      int skip,
                                      int limit,
                                      List<String> attributes,
                                      List<String> attributeTypes,
                                      List<ListOperand> operands,
                                      List<String> searchKeys) {
        return curationRepository.listInstances(className, skip, limit, attributes,
                    attributeTypes, operands, searchKeys);
    }
    
    public InstanceList listInstances(String className,
                                      int skip,
                                      int limit,
                                      String text) {
        return curationRepository.listInstances(className, skip, limit, text);
    }
    
    public SimpleInstance findInstance(String displayName,
                                       List<String> clsNames) {
        return curationRepository.findInstance(displayName, clsNames);
    }
    
    /**
     * Find instances for a list of dbIds. The returned DatabaseObjects are fully loaded.
     * @param dbIds
     * @return
     */
    public List<DatabaseObject> findInstancesByIds(List<Long> dbIds) {
        return curationRepository.findInstances(dbIds);
    }

    /**
     * Lightweight alternative to findInstancesByIds() for callers that only need a label,
     * not a full DatabaseObject -- avoids the expensive relationship-traversal query that
     * findInstances()/findById() use, which can hang for heavily cross-referenced entities.
     * @param dbIds
     * @return
     */
    public List<DbIdDisplayName> findDisplayNamesByDbIds(List<Long> dbIds) {
        return curationRepository.findDisplayNamesByDbIds(dbIds);
    }

    /**
     * Lightweight dbId-level structure (inputs, outputs, catalysts, regulators) of a set of
     * reactions, for callers that need to compare a reaction's structure without loading full
     * DatabaseObjects (e.g. the pathway diagram content validator).
     * @param dbIds
     * @return
     */
    public List<ReactionStructure> findReactionStructuresByDbIds(List<Long> dbIds) {
        return curationRepository.findReactionStructuresByDbIds(dbIds);
    }

    /**
     * Lightweight hasModifiedResidue entries (dbId + psiMod label) for a set of
     * EntityWithAccessionedSequence instances, for callers that need to compare drawn
     * "node feature" marks without loading full DatabaseObjects (e.g. the pathway diagram
     * content validator).
     * @param dbIds
     * @return
     */
    public List<EwasModifiedResidues> findModifiedResiduesByDbIds(List<Long> dbIds) {
        return curationRepository.findModifiedResiduesByDbIds(dbIds);
    }

    public Long getNextDbId(){
        return curationRepository.nextDbId();
    }

    public List<String> getSchemaClasses() {
        return curationRepository.getSchemaClasses();
    }
    
    public void persitInstances(UserInstances instances,
                                String accountName) throws Exception {
        fileRepository.persist(instances, getFileForPersistedInstances(accountName));
    }

    public UserInstances loadUserInstances(String accountName) throws Exception {
        return fileRepository.load(getFileForPersistedInstances(accountName));
    }

    public List<UserInstanceBackupSummary> listUserInstanceBackups(String accountName) {
        return fileRepository.listBackups(getFileForPersistedInstances(accountName));
    }

    public UserInstances loadUserInstanceBackup(String accountName, String backupFileName) throws Exception {
        return fileRepository.loadBackup(getFileForPersistedInstances(accountName), backupFileName);
    }

    private String getFileForPersistedInstances(String accountName) {
        File file = new File(toolEnv.getFileRepoDir() + File.separator + accountName, accountName + ".json");
        return file.getAbsolutePath();
    }
    
    /**
     * Find existing instances in the database that match the defining attributes of
     * the passed {@link SimpleInstance}.
     * <p>
     * Steps:
     * <ol>
     *   <li>Load the schema attribute definitions for the instance's schema class.</li>
     *   <li>For each attribute whose defining type is ALL_DEFINING or ANY_DEFINING,
     *       look up the corresponding value in the instance's attribute map and wrap
     *       it in a {@link DefiningAttributeValue}, noting whether it is a reference
     *       (instance-type) attribute so the Cypher layer knows to match by dbId.</li>
     *   <li>Delegate to the repository which calls
     *       {@code CypherQueryUtilities.findMatchingInstancesByDefiningAttributes}.</li>
     * </ol>
     *
     * @param instance the candidate instance whose defining attributes are used as the search key
     * @return list of lightweight {@link SimpleInstance} shells for matched instances,
     *         empty if none found or if no defining attributes have values
     * @throws Exception if the schema attributes cannot be loaded
     */
    public List<SimpleInstance> findMatchedInstances(SimpleInstance instance) throws Exception {
        String schemaClassName = instance.getSchemaClassName();
        List<CurationAttribute> attributes = getAttributes(schemaClassName);
        if (attributes == null || attributes.isEmpty())
            return Collections.emptyList();

        Map<String, DefiningAttributeValue> definingAttributeValues = new HashMap<>();
        for (CurationAttribute attr : attributes) {
            DefiningType definingType = attr.getDefiningType();
            // Only ALL_DEFINING and ANY_DEFINING attributes are used for matching
            if (definingType == null
                    || definingType == DefiningType.NONE_DEFINING
                    || definingType == DefiningType.UNDEFINED)
                continue;
            String attrName = attr.getName();
            Object value = instance.getAttribute(attrName);
            if (value == null)
                continue; // No value provided for this defining attribute — skip it

            // Determine if this is a reference (relationship) attribute.
            // For reference attributes the value is a SimpleInstance or a List thereof;
            // the Cypher layer will match by dbId.
            boolean isReference = isInstanceType(schemaClassName, attrName);
            Object searchValue;
            if (isReference) {
                // Extract dbId(s) so the Cypher query can match on the relationship target
                if (value instanceof List) {
                    List<Long> dbIds = new ArrayList<>();
                    for (Object item : (List<?>) value) {
                        if (item instanceof SimpleInstance) {
                            Long dbId = ((SimpleInstance) item).getDbId();
                            if (dbId != null)
                                dbIds.add(dbId);
                        }
                    }
                    if (dbIds.isEmpty())
                        continue;
                    searchValue = dbIds;
                } else if (value instanceof SimpleInstance) {
                    Long dbId = ((SimpleInstance) value).getDbId();
                    if (dbId == null)
                        continue;
                    searchValue = dbId;
                } else {
                    continue; // Unexpected type — skip
                }
            } else {
                searchValue = value;
            }
            definingAttributeValues.put(attrName, new DefiningAttributeValue(searchValue, definingType, isReference));
        }

        if (definingAttributeValues.isEmpty())
            return Collections.emptyList();

        return curationRepository.findMatchedInstances(schemaClassName, definingAttributeValues);
    }

    public void deletePersistedInstances(String accountName) throws Exception {
        fileRepository.deleteFile(getFileForPersistedInstances(accountName));
    }
    public EventTree getEventTree(String speciesName) {
        return curationRepository.getEventTree(speciesName);
    }

    public SimpleInstance fetchReactionWithParticipants(Long dbId) {
        return curationRepository.fetchReactionWithParticipants(dbId);
    }

    public Boolean delete(DatabaseObject obj, InstanceEdit ie) throws Exception {
        return curationRepository.delete(obj, ie);
    }
    
    public Deleted deleteByDeleted(Deleted deleted, InstanceEdit ie) throws Exception {
        // Make sure the deleted objects are fully loaded
        List<Integer> deletedDbIds = deleted.getDeletedInstanceDbId();
        List<DatabaseObject> toBeDeleted = new ArrayList<>();
        if (deletedDbIds != null && deletedDbIds.size() > 0) {
            for (Integer dbId : deletedDbIds) {
                DatabaseObject obj = findById(dbId.longValue());
                if (obj != null)
                    toBeDeleted.add(obj);
            }           
        }
        return curationRepository.deleteByDeleted(deleted, toBeDeleted, ie);
    }
    
    public void addModifiedIE(DatabaseObject target, InstanceEdit modifiedIE) throws Exception {
        curationRepository.addModifiedIE(target, modifiedIE);
    }

    public void addModifiedIEAndRenderedInstance(DatabaseObject target,
                                                  InstanceEdit modifiedIE,
                                                  List<Long> renderedInstanceDbIds) throws Exception {
        curationRepository.addModifiedIEAndRenderedInstance(target, modifiedIE, renderedInstanceDbIds);
    }

    public Collection<NamedReferrerList> getReferrers(Long dbId) throws Exception {
        return curationRepository.getReferrers(dbId);
    }
    
    /**
     * A recursive way to get the new DatabaseObject in the passed object's reference graph.
     * Note: If a reference is an updated instance using a new instance, this new instance
     * is not included since its dbId will not get updated.
     * @param obj instance to inspect for nested new objects
     * @return all nested objects whose dbId is still negative
     */
    public Set<DatabaseObject> grepNewInstances(DatabaseObject obj) {
        Set<DatabaseObject> newInstances = new HashSet<>();
        if (obj.getDbId() < 0)
            newInstances.add(obj);
        grepNewInstances(obj, newInstances);
        return newInstances;
    }
    
    private void grepNewInstances(DatabaseObject obj, Set<DatabaseObject> newInstances) {
        Map<String, Object> field2value = CuratorToolWSUtils.getAllFields(obj, false);
        // Recursive calling to store all new instances
        for (String field : field2value.keySet()) {
            Object value = field2value.get(field);
            if (value instanceof DatabaseObject) {
                DatabaseObject valueObj = (DatabaseObject) value;
                if (valueObj.getDbId() != null && valueObj.getDbId() < 0) {
                    if (!newInstances.contains(valueObj)) {
                        newInstances.add(valueObj);
                        grepNewInstances(valueObj, newInstances);
                    }
                }
            }
            else if (value instanceof Set || value instanceof List) { // Maybe set of list
                for (Iterator<?> it = ((Collection<?>) value).iterator(); it.hasNext();) {
                    Object item = it.next();
                    DatabaseObject valueObj = null;
                    if (item instanceof DatabaseObject) {
                        valueObj = (DatabaseObject) item;
                    }
                    else if (item instanceof StoichiometryObject) {
                        StoichiometryObject stoichiometryObject = (StoichiometryObject) item;
                        valueObj = stoichiometryObject.getObject();
                    }

                    if (valueObj == null || 
                       (valueObj.getDbId() != null && valueObj.getDbId() > 0) || 
                       newInstances.contains(valueObj))
                        continue; // do nothing

                    newInstances.add(valueObj);
                    grepNewInstances(valueObj, newInstances);
                }
            } 
        }
    }
    
    public String querySpeciesAbbreviation(Long speciesDbId) {
        return curationRepository.querySpeciesAbbreviation(speciesDbId);
    }
    
    /**
     * If the passed instance has less InstanceEdit than the saved one,
     * return true. 
     * @param instance
     * @return
     */
    public boolean isConflictWithStored(SimpleInstance instance) {
        if (instance.getDbId() == null || instance.getDbId() < 0)
            return false; // This is new
        DatabaseObject stored = findById(instance.getDbId());
        if (stored == null)
            return false; // This instance may be deleted. We can save it again.
        // TODO: Updated for the list once the change is updated
        SimpleInstance modified = instance.getAttributes() == null ? 
                null :
                (SimpleInstance) instance.getAttribute(ReactomeJavaConstants.modified);
        Long ieDbId = modified == null ? null : modified.getDbId();
        Long storedIeDbId = stored.getModified() == null ? null : stored.getModified().getDbId();
        return !Objects.equals(ieDbId, storedIeDbId);
    }

    public Set<Taxon> grepSpecies(Long dbId, String followAttributes, String schemaClass) {
        return this.curationRepository.grepSpecies(dbId, followAttributes, schemaClass);
    }
}
