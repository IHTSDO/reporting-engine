package org.ihtsdo.termserver.scripting.domain;

import java.util.*;

public interface Expressable extends ScriptConstants {

	DefinitionStatus getDefinitionStatus();
	
	Collection<RelationshipGroup> getRelationshipGroups(CharacteristicType characteristicType);

	Set<Relationship> getRelationships(CharacteristicType charType, ActiveState active);
	
	Set<Relationship> getRelationships(CharacteristicType charType, Concept type, ActiveState active);

	Collection<Concept> getParents(CharacteristicType charType);

	boolean isActiveSafely();

	String toExpression(CharacteristicType charType);
}
