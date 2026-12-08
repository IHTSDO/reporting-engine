package org.ihtsdo.termserver.scripting.domain;

import java.util.*;
import java.util.stream.Collectors;

import org.ihtsdo.otf.rest.client.terminologyserver.pojo.Component;
import org.ihtsdo.otf.utils.StringUtils;
import org.ihtsdo.termserver.scripting.util.SnomedUtils;
import org.snomed.otf.script.Script;

import com.google.gson.annotations.Expose;
import com.google.gson.annotations.SerializedName;

/**
 * A component that can be inactivated with a reason (its inactivation indicator) and
 * pointed at its replacements (its historical associations), ie a Concept or a Description.
 */
public abstract class ComponentWithAssociations extends Component implements ScriptConstants {

	@SerializedName("inactivationIndicator")
	@Expose
	private InactivationIndicator inactivationIndicator;

	@SerializedName("associationTargets")
	@Expose
	private AssociationTargets associationTargets;

	//Note that these values are used when loading from RF2 where multiple entries can exist.
	//When interacting with the TS, only one inactivation indicator is used (see above).
	private List<InactivationIndicatorEntry> inactivationIndicatorEntries;

	private List<AssociationEntry> associationEntries;

	@Override
	public boolean equals(Object other) {
		//A component's identity is its id.  Inactivation indicators and associations are state, so play no part
		return super.equals(other);
	}

	@Override
	public int hashCode() {
		return super.hashCode();
	}

	public InactivationIndicator getInactivationIndicator() {
		return inactivationIndicator;
	}

	/**
	 * Sets the inactivation reason as an edit, bringing the inactivation indicator entries into line:
	 * one entry is reused (or created) to carry the reason, and any other active entries are inactivated.
	 */
	public void setInactivationIndicator(InactivationIndicator ii) {
		this.inactivationIndicator = ii;

		if (ii == null) {
			//Consider we might want to inactivate any inactivation indicator entries here
			return;
		}

		//Do we already have an inactivation indicator to modify, or are we creating a new one?
		String reasonSCTID = SnomedUtils.translateInactivationIndicator(ii);
		//Attempt reuse of existing inactivation indicator as follows:  active and matching reason, inactivate and matching reason
		//active and not matching, inactive and not matching.
		if (reuseInactivationIndicator(reasonSCTID, true, true) ||
				reuseInactivationIndicator(reasonSCTID, false, true) ||
				reuseInactivationIndicator(reasonSCTID, true, false) ||
				reuseInactivationIndicator(reasonSCTID, false, false)) {
			return;
		}
		//If we get here, we need to create a new inactivation indicator entry
		InactivationIndicatorEntry iie = InactivationIndicatorEntry.withDefaults(this, reasonSCTID);
		this.getInactivationIndicatorEntries().add(iie);
	}

	private boolean reuseInactivationIndicator(String reasonSCTID, boolean existingActive, boolean matchingReason) {
		for (InactivationIndicatorEntry iie : getInactivationIndicatorEntries()) {
			if (iie.isActiveSafely() == existingActive &&
					iie.getInactivationReasonId().equals(reasonSCTID) == matchingReason) {
				//If we're active and we match, we don't actually have to do anything - indicator is already set correctly
				if (!existingActive || !matchingReason) {
					iie.setInactivationReasonId(reasonSCTID);
					iie.setActive(true);
					iie.setDirty();
				}
				inactivateOtherInactivationIndicators(iie);
				return true;
			}
		}
		return false;
	}

	private void inactivateOtherInactivationIndicators(InactivationIndicatorEntry keep) {
		//There can be only one active inactivation indicator
		for (InactivationIndicatorEntry iie : getInactivationIndicatorEntries()) {
			if (iie != keep && iie.isActiveSafely()) {
				//If we're not reusing this SCTID, set it to inactive
				iie.setActive(false);
			}
		}
	}

	/**
	 * Adds an inactivation indicator entry as an edit.  If it's active, it becomes the inactivation
	 * reason and any other active entries are inactivated.
	 */
	public void addInactivationIndicator(InactivationIndicatorEntry i) {
		//Replace any indicators with the same UUID
		getInactivationIndicatorEntries().remove(i);
		getInactivationIndicatorEntries().add(i);
		if (i.isActiveSafely()) {
			inactivateOtherInactivationIndicators(i);
			recordInactivationIndicator(SnomedUtils.translateInactivationIndicator(i.getInactivationReasonId()));
		}
	}

	/**
	 * Records the inactivation reason as found, without changing any inactivation indicator entries.
	 */
	protected void recordInactivationIndicator(InactivationIndicator ii) {
		this.inactivationIndicator = ii;
	}

	/**
	 * Records an inactivation indicator entry as found, eg when loading RF2, without changing any other
	 * entries, so that reports see what was actually published.
	 */
	public void recordInactivationIndicator(InactivationIndicatorEntry i) {
		//Replace any indicators with the same UUID
		getInactivationIndicatorEntries().remove(i);
		getInactivationIndicatorEntries().add(i);
		if (isOverallDeterminantOfInactivationReason(i) && i.isActiveSafely()) {
			recordInactivationIndicator(SnomedUtils.translateInactivationIndicator(i.getInactivationReasonId()));
		}
	}

	private boolean isOverallDeterminantOfInactivationReason(InactivationIndicatorEntry i) {
		//Is this the newest entry of all the inactivation indicators we have for this component?
		//An empty effective time indicates an unpublished change, which is always the newest.
		if (StringUtils.isEmpty(i.getEffectiveTime())) {
			return true;
		}
		for (InactivationIndicatorEntry other : getInactivationIndicatorEntries()) {
			if (other.equals(i)) {
				continue;
			}
			if (StringUtils.isEmpty(other.getEffectiveTime())
					|| other.getEffectiveTime().compareTo(i.getEffectiveTime()) > 0) {
				return false;
			}
		}
		return true;
	}

	public List<InactivationIndicatorEntry> getInactivationIndicatorEntries() {
		if (inactivationIndicatorEntries == null) {
			inactivationIndicatorEntries = new ArrayList<>();
		}
		return inactivationIndicatorEntries;
	}

	public List<InactivationIndicatorEntry> getInactivationIndicatorEntries(ActiveState activeState) {
		if (activeState.equals(ActiveState.BOTH)) {
			return getInactivationIndicatorEntries();
		} else {
			boolean isActive = activeState.equals(ActiveState.ACTIVE);
			List<InactivationIndicatorEntry> selectedInactivationIndicatortEntries = new ArrayList<>();
			for (InactivationIndicatorEntry i : getInactivationIndicatorEntries()) {
				if (i.isActiveSafely() == isActive) {
					selectedInactivationIndicatortEntries.add(i);
				}
			}
			return selectedInactivationIndicatortEntries;
		}
	}

	public void setInactivationIndicatorEntries(
			List<InactivationIndicatorEntry> inactivationIndicatorEntries) {
		this.inactivationIndicatorEntries = inactivationIndicatorEntries;
	}

	public InactivationIndicatorEntry getInactivationIndicatorEntry(String indicatorId) {
		for (InactivationIndicatorEntry i : getInactivationIndicatorEntries()) {
			if (i.getId().equals(indicatorId)) {
				return i;
			}
		}
		return null;
	}

	public InactivationIndicatorEntry getFirstActiveInactivationIndicatorEntry() {
		InactivationIndicatorEntry found = null;
		for (InactivationIndicatorEntry i : getInactivationIndicatorEntries()) {
			if (i.isActiveSafely()) {
				if (found != null) {
					throw new IllegalStateException("Multiple active inactivation indicators found for " + this);
				} else {
					found = i;
				}
			}
		}
		return found;
	}

	public AssociationTargets getAssociationTargets() {
		if (associationTargets == null) {
			associationTargets = new AssociationTargets();
		}
		return associationTargets;
	}

	public void setAssociationTargets(AssociationTargets associationTargets) {
		this.associationTargets = associationTargets;
	}

	public List<AssociationEntry> getAssociationEntries() {
		if (associationEntries == null) {
			associationEntries = new ArrayList<>();
		}
		return associationEntries;
	}

	public List<AssociationEntry> getAssociationEntries(ActiveState activeState) {
		return getAssociationEntries(activeState, false); //All associations by default
	}

	public List<AssociationEntry> getAssociationEntries(ActiveState activeState, boolean historicalAssociationsOnly) {
		return getAssociationEntries(activeState, null, historicalAssociationsOnly);
	}

	public List<AssociationEntry> getAssociationEntries(ActiveState activeState, String refsetId, boolean historicalAssociationsOnly) {
		return getAssociationEntries().stream()
				.filter(a -> a.hasActiveState(activeState))
				.filter(a -> refsetId == null || a.getRefsetId().contentEquals(refsetId))
				.filter(a -> !historicalAssociationsOnly || Script.isHistoricalRefset(a.getRefsetId()))
				.collect(Collectors.toCollection(ArrayList::new));
	}

	public AssociationEntry getAssociationEntry(String assocId) {
		for (AssociationEntry a : getAssociationEntries()) {
			if (a.getId().equals(assocId)) {
				return a;
			}
		}
		return null;
	}
}
