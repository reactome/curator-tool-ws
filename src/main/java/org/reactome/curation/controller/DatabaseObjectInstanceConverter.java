package org.reactome.curation.controller;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.gk.model.InstanceNotFoundException;
import org.gk.model.ReactomeJavaConstants;
import org.reactome.curation.model.CurationAttribute;
import org.reactome.curation.util.CuratorToolWSUtils;
import org.reactome.curation.model.SimpleInstance;
import org.reactome.curation.service.CurationService;
import org.reactome.curation.service.InstanceEditManager;
import org.reactome.server.graph.domain.model.Complex;
import org.reactome.server.graph.domain.model.DatabaseObject;
import org.reactome.server.graph.domain.model.Event;
import org.reactome.server.graph.domain.model.InstanceEdit;
import org.reactome.server.graph.domain.model.Polymer;
import org.reactome.server.graph.domain.model.ReactionLikeEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * This class is used to do a two away converting between a DatabaseObject and a SimpleInstance object
 * for the controller.
 * @author wug
 *
 */
@Component // So a Bean for this class can be auto-created.
@SuppressWarnings("rawtypes")
public class DatabaseObjectInstanceConverter {
    private final static Logger logger = LoggerFactory.getLogger(DatabaseObjectInstanceConverter.class);
    
    @Autowired
    private CurationService curationService;
    @Autowired
    private InstanceEditManager instanceEditManager;
    
    public DatabaseObjectInstanceConverter() {    
    }
    
    /**
     * Convert a DatabaseObject object to a SimpleInstance object. This converting implements a shallow layer, 
     * i.e. the referred Object is converted in a shell SimpleInstance only, having dbId, displayName and 
     * class name to control the output. 
     * @param databaseObject
     * @return
     */
    @SuppressWarnings({"unchecked"})
    public SimpleInstance convert(DatabaseObject databaseObject) throws Exception {
        SimpleInstance instance = convertInShell(databaseObject);
        List<CurationAttribute> attributes = curationService.getAttributes(databaseObject.getSchemaClass());
        for (CurationAttribute attribute : attributes) {
            // There is a bug with deletion. Disable it for the time being
            // These attributes don't have properties
            if (attribute.getProperties() == null)
                continue;
            Object value;
            // ReactionLikeEvent.getInput()/getOutput(), Complex.getHasComponent(), and
            // Polymer.getRepeatedUnit() just iterate their underlying relationship Set in
            // whatever order Spring Data Neo4j happened to load it in - NOT the curator-defined
            // order recorded in each relationship's "order" property. Resolve these attributes
            // from the raw, order-sortable relationship entities instead of invoking the getter
            // directly.
            if (databaseObject instanceof ReactionLikeEvent &&
                (attribute.getName().equals(ReactomeJavaConstants.input) || attribute.getName().equals(ReactomeJavaConstants.output))) {
                ReactionLikeEvent rle = (ReactionLikeEvent) databaseObject;
                value = CuratorToolWSUtils.getOrderedPhysicalEntities(
                        attribute.getName().equals(ReactomeJavaConstants.input) ? rle.getInputs() : rle.getOutputs());
            } else if (databaseObject instanceof Complex && attribute.getName().equals(ReactomeJavaConstants.hasComponent)) {
                value = CuratorToolWSUtils.getOrderedPhysicalEntities(((Complex) databaseObject).getComponents());
            } else if (databaseObject instanceof Polymer && attribute.getName().equals(ReactomeJavaConstants.repeatedUnit)) {
                value = CuratorToolWSUtils.getOrderedPhysicalEntities(((Polymer) databaseObject).getRepeatedUnits());
            } else {
                String methodName = "get" + attribute.getName().substring(0, 1).toUpperCase() + attribute.getName().substring(1);
                Method method = databaseObject.getClass().getMethod(methodName);
                value = method.invoke(databaseObject);
            }
            if (value == null)
                continue;
            Object convertedValue = null;
            // It actually returns a LinkedHashSet from the data model. Therefore, check
            // as collection
            if (value instanceof Collection<?>) {
                Collection<?> valueList = (Collection<?>) value;
                convertedValue = new ArrayList<>();
                for (Object value1 : valueList) {
                    if (value1 instanceof DatabaseObject) {
                        SimpleInstance convertedValue1 = convertInShell((DatabaseObject)value1);
                        ((List)convertedValue).add(convertedValue1);
                    }
                    else
                        ((List)convertedValue).add(value1); // Nothing needs to be done
                }
            }
            else {
                if (value instanceof DatabaseObject)
                    convertedValue = convertInShell((DatabaseObject)value);
                else
                    convertedValue = value;
            }
            instance.setAttribute(attribute.getName(), convertedValue);
        }
        return instance;
    }
    
    public SimpleInstance convertInShell(DatabaseObject databaseObject) {
        SimpleInstance instance = new SimpleInstance();
        instance.setDbId(databaseObject.getDbId());
        instance.setDisplayName(databaseObject.getDisplayName());
        // cannot use getClassName() here since the returned value is not the actual
        // Java class name. e.g. protein is used for some EWAS
//        instance.setSchemaClassName(databaseObject.getClassName());
        instance.setSchemaClassName(databaseObject.getSchemaClass());
        return instance;
    }
    
    /**
     * Convert a SimpleInstance object into a DatabaseObject object.
     * @param instance
     * @return
     * @throws Exception
     */
    public DatabaseObject convert(SimpleInstance instance) throws Exception {
        // To avoid an infinity loop
        Map<Long, DatabaseObject> id2obj = new HashMap<>();
        DatabaseObject databaseObject = convert(instance, id2obj);
        return databaseObject;
    }
    
    public DatabaseObject convert(SimpleInstance instance, Boolean createIE) throws Exception {
        // To avoid an infinity loop
        Map<Long, DatabaseObject> id2obj = new HashMap<>();
        DatabaseObject databaseObj = this.convert(instance, id2obj);
        if (createIE) {
             InstanceEdit ie = createInstanceEdit(instance);
            if (instance.getDbId() < 0)
                databaseObj.setCreated(ie);
            else {
                List<InstanceEdit> modifiedList = databaseObj.getModifiedList();
                // If the modifiedList is not defined, we need to create it
                if (modifiedList == null) {
                    modifiedList = new ArrayList<>();
                }
                addInstanceEditIfAbsent(modifiedList, ie);
                databaseObj.setModifiedList(modifiedList);
                databaseObj.setModified(ie);
                if (databaseObj instanceof Event && instance.isStructureModified()) {
                    Event event = (Event) databaseObj;
                    List<InstanceEdit> structureModified = event.getStructureModified();
                    if (structureModified == null)
                        structureModified = new ArrayList<>();
                    addInstanceEditIfAbsent(structureModified, ie);
                    // Set it back regardless event has this property
                    event.setStructureModified(structureModified);
                }
            }
            // Get the new instances so that we can add created
            // There is no need for the modified slot
            Set<Long> newDbIds = new HashSet<>();
            grepNewInstanceDbIds(instance, newDbIds);
            newDbIds.stream().forEach(dbId -> {
                DatabaseObject valueObj = id2obj.get(dbId);
                if (valueObj != null) // Just in case
                    valueObj.setCreated(ie); 
            });
        }
        return databaseObj;
    }
    
    /**
     * Add ie to the passed list unless it is already there. InstanceEditManager reuses the same
     * InstanceEdit for a person for a short period, so a second commit of the same instance within
     * that window sends back a list that already contains ie (as a separate object with the same
     * dbId). Appending it again would create a duplicate modifiedList/structureModified relationship.
     */
    private void addInstanceEditIfAbsent(List<InstanceEdit> ieList, InstanceEdit ie) {
        if (ie.getDbId() != null) {
            for (InstanceEdit existing : ieList) {
                if (existing != null && ie.getDbId().equals(existing.getDbId()))
                    return;
            }
        }
        else if (ieList.contains(ie))
            return;
        ieList.add(ie);
    }

    private void grepNewInstanceDbIds(SimpleInstance instance, Set<Long> dbIds) {
        if (instance.getAttributes() != null) {
            for (String attName : instance.getAttributes().keySet()) {
                Object attValue = instance.getAttribute(attName); 
                if (attValue == null)
                    continue;
                if (attValue instanceof SimpleInstance) {
                    SimpleInstance valueInst = (SimpleInstance) attValue;
                    if (valueInst.getDbId() < 0) {
                        if (dbIds.contains(valueInst.getDbId()))
                            continue; // Checked already
                        grepNewInstanceDbIds(valueInst, dbIds);
                        dbIds.add(valueInst.getDbId());
                    }
                }
                else if (attValue instanceof List) {
                    List valueList = (List) attValue;
                    if (valueList.size() == 0 || !(valueList.get(0) instanceof SimpleInstance))
                        continue;
                    for (int i = 0; i < valueList.size(); i++) {
                        SimpleInstance valueInst = (SimpleInstance) valueList.get(i);
                        if (valueInst == null)
                            continue; // Just in case
                        if (dbIds.contains(valueInst.getDbId()))
                            continue; // Checked already
                        grepNewInstanceDbIds(valueInst, dbIds);
                        dbIds.add(valueInst.getDbId());
                    }
                }
            }
        }
    }
    
    public InstanceEdit createInstanceEdit(SimpleInstance instance) throws Exception {
        return this.instanceEditManager.createInstanceEdit(instance);
    }

    public InstanceEdit createInstanceEdit(Long personId) throws InstanceNotFoundException {
        return this.instanceEditManager.createInstanceEdit(personId);
    }

    /**
     * Evict the cached InstanceEdit for a person. Call this after a failed write so that an
     * InstanceEdit that may not have been stored is not reused.
     */
    public void clearInstanceEditCache(Long personId) {
        if (personId != null)
            this.instanceEditManager.clearCacheForPerson(personId);
    }
    
    private DatabaseObject convert(SimpleInstance instance,
                                   Map<Long, DatabaseObject> id2object) throws Exception {
        // An instance may refer to itself via some loop either because of the true biology
        // (e.g. loop) or by curation error. Therefore, we have to check if this instance has
        // been converted already to avoid falling into a infinity loop.
        if (id2object.containsKey(instance.getDbId()))
            return id2object.get(instance.getDbId()); 
        DatabaseObject databaseObject = newInstance(instance);
        id2object.put(instance.getDbId(), databaseObject);
        // The basic information
        databaseObject.setDbId(instance.getDbId());
        databaseObject.setDisplayName(instance.getDisplayName());
        if (instance.getAttributes() == null)
            return databaseObject; // Nothing else to do.
        // Assign attributes
        for (String attributeName : instance.getAttributes().keySet()) {
            // Ignore dbId and displayName here since they should be handled already
            if (attributeName.equals("dbId") || attributeName.equals("displayName"))
                continue;
            Object value = instance.getAttributes().get(attributeName);
            if (value instanceof SimpleInstance) { // Need to convert the value to DatabaseObject
                value = convert((SimpleInstance)value, id2object);
            }
            else if (value instanceof Collection) { 
                Optional<?> any = ((Collection) value).stream().findAny();
                if (any.isEmpty())
                    continue; // Do nothing
                Object anyValue = any.get();
                if (anyValue instanceof SimpleInstance) {
                    // Need to convert the list to a list of SimpleInstance
                    List<DatabaseObject> tmpList = new ArrayList<>();
                    for (Object obj : (Collection)value) {
                        DatabaseObject tmpObj = convert((SimpleInstance)obj, id2object);
                        tmpList.add(tmpObj);
                    }
                    value = tmpList;
                }
            }
            Method setMethod = CuratorToolWSUtils.getSetMethod(attributeName, value, databaseObject);
            if (setMethod == null) { // This should not occur since getSetMethod has checked already. Just in case!
                logger.error("Cannot find a set method for " + attributeName + " in " + instance.getSchemaClassName());
                continue;
            }
            value = CuratorToolWSUtils.convertValueForSetMethod(setMethod, value);
            setMethod.invoke(databaseObject, value);
        }
        return databaseObject;
    }
    
    private DatabaseObject newInstance(SimpleInstance instance) throws Exception {
        Class<? extends DatabaseObject> cls = instance.getGraphModelClass();
        if (cls == null)
            return instance;
        // Find the constructor having no parameters
        Constructor<?> defaultConstructor = null;
        for (Constructor<?> c : cls.getConstructors()) {
            if (c.getGenericParameterTypes().length == 0) {
                defaultConstructor = c;
                break;
            }
        }
        if (defaultConstructor == null)
            throw new IllegalStateException("Cannot create an object of " + instance.getSchemaClassName() + ": No default constructor.");
        return (DatabaseObject) defaultConstructor.newInstance();
    }

}
