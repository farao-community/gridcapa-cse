/*
 * Copyright (c) 2021, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package com.farao_community.farao.cse.network_processing.busbar_change;

import com.powsybl.commons.PowsyblException;
import com.powsybl.iidm.network.BoundaryLine;
import com.powsybl.iidm.network.Branch;
import com.powsybl.iidm.network.BranchAdder;
import com.powsybl.iidm.network.Bus;
import com.powsybl.iidm.network.Connectable;
import com.powsybl.iidm.network.Identifiable;
import com.powsybl.iidm.network.Line;
import com.powsybl.iidm.network.LineAdder;
import com.powsybl.iidm.network.Network;
import com.powsybl.iidm.network.PhaseTapChanger;
import com.powsybl.iidm.network.PhaseTapChangerAdder;
import com.powsybl.iidm.network.Switch;
import com.powsybl.iidm.network.TieLine;
import com.powsybl.iidm.network.TwoSides;
import com.powsybl.iidm.network.TwoWindingsTransformer;
import com.powsybl.iidm.network.TwoWindingsTransformerAdder;
import com.powsybl.iidm.network.VoltageLevel;
import com.powsybl.openrao.commons.OpenRaoException;
import com.powsybl.ucte.converter.util.UcteConverterConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * This class exposes useful methods to modify a network
 *
 * @author Peter Mitri {@literal <peter.mitri@rte-france.com>}
 */
public class NetworkModifier {
    private static final Logger LOGGER = LoggerFactory.getLogger(NetworkModifier.class);

    private final Network network;
    private Set<Bus> busesToRemove;
    private final Map<String, List<String>> identifiableAliases = new HashMap<>();

    public NetworkModifier(Network network) {
        this.network = network;
        this.busesToRemove = new HashSet<>();
    }

    public Network getNetwork() {
        return network;
    }

    /**
     * Create a bus with a given ID, on a given voltage level
     * Use a given reference bus to copy generators and loads
     *
     * @param newBusId:       the ID of the new bus
     * @param voltageLevelId: the ID of the voltage level
     * @return the bus created
     */
    public Bus createBus(String newBusId, String voltageLevelId) {
        try {
            VoltageLevel voltageLevel = network.getVoltageLevel(voltageLevelId);
            Bus newBus = voltageLevel.getBusBreakerView().newBus()
                .setId(newBusId)
                .setFictitious(false)
                .setEnsureIdUnicity(true)
                .add();
            findAndSetGeographicalName(newBus, voltageLevel);
            LOGGER.debug("New bus '{}' has been created", newBus.getId());
            return newBus;
        } catch (PowsyblException e) {
            throw new OpenRaoException(String.format("Could not create bus %s", newBusId), e);
        }
    }

    /**
     * Remove a bus from the network
     */
    public void removeBus(Bus bus) {
        // Should be done after committing branch changes
        busesToRemove.add(bus);
        LOGGER.debug("Bus {} has been removed", bus.getId());
    }

    private void effectivelyRemoveBus(Bus bus) {
        // Should be done after committing branch changes
        bus.getVoltageLevel().getBusBreakerView().removeBus(bus.getId());
    }

    /**
     * Create a switch on a given voltage level between two given buses
     * Set its current limit to a given value and its open/close status to a given status
     *
     * @param voltageLevel: the voltage level object
     * @param bus1Id:       the ID of the first bus
     * @param bus2Id:       the ID of the second bus
     * @param currentLimit: the value of the currentLimit
     * @param open:         a boolean that describes if the switch is open or close
     * @return the switch object created
     */
    public Switch createSwitch(VoltageLevel voltageLevel, String bus1Id, String bus2Id, Double currentLimit, boolean open) {
        try {
            String switchId = String.format("%s %s 1", bus2Id, bus1Id);
            if (voltageLevel.getBusBreakerView().getSwitch(switchId) != null) {
                // Switch has already been created (by other RA)
                return voltageLevel.getBusBreakerView().getSwitch(switchId);
            }
            Switch newSwitch = voltageLevel.getBusBreakerView().newSwitch()
                .setId(switchId)
                .setBus1(bus1Id)
                .setBus2(bus2Id)
                .setOpen(open)
                .setFictitious(false)
                .setEnsureIdUnicity(true)
                .add();
            if (currentLimit != null) {
                newSwitch.setProperty(UcteConverterConstants.CURRENT_LIMIT_PROPERTY_KEY, String.valueOf((int) currentLimit.doubleValue()));
            }
            LOGGER.debug("New switch '{}' has been created", newSwitch.getId());
            return newSwitch;
        } catch (PowsyblException e) {
            throw new OpenRaoException(String.format("Could not create switch between %s and %s", bus1Id, bus2Id), e);
        }
    }

    /**
     * Remove a switch from the network
     */
    public void removeSwitch(Switch networkSwitch) {
        networkSwitch.getVoltageLevel().getBusBreakerView().removeSwitch(networkSwitch.getId());
        LOGGER.debug("Switch {} has been removed", networkSwitch.getId());
    }

    /**
     * Move a branch's given side to a given bus
     * (The method actually copies the branch to a new one then deletes it)
     *
     * @param branch the branch to move
     * @param side   the side of the branch to move
     * @param bus    the new bus to connect to the side
     */
    public void moveBranch(Branch<?> branch, TwoSides side, Bus bus) {
        // In case line has already been modified on the other side, then modify the new line instead
        // For example if we have a line "NODE1 NODE2"
        // RA1 moves side 1 : then the line is replaced with "FBUS1 NODE2" (FBUS = fictitious bus)
        // RA2 moves side 2 : then the line "FBUS1 NODE2" should be replaced with "FBUS1 FBUS2"
        // (instead of replacing "NODE1 NODE2" with "NODE1 FBUS2")
        try {
            switch (branch) {
                case TwoWindingsTransformer twoWindingsTransformer ->
                        moveTwoWindingsTransformer(twoWindingsTransformer, side, bus);
                case TieLine tieLine -> moveTieLine(tieLine, side, bus);
                case Line line -> moveLine(line, side, bus);
                default -> throw new OpenRaoException(String.format("Cannot move %s of type %s", branch.getId(), branch.getClass()));
            }
        } catch (PowsyblException e) {
            throw new OpenRaoException(String.format("Could not move line %s", branch.getId()), e);
        }
    }

    private static String generateUcteId(String node1, String node2, String suffix) {
        return String.format("%1$8s %2$8s %3$s", node1, node2, suffix);
    }

    private static void findAndSetGeographicalName(Bus bus, VoltageLevel voltageLevel) {
        for (Bus otherBus : voltageLevel.getBusBreakerView().getBuses()) {
            if (otherBus.hasProperty(UcteConverterConstants.GEOGRAPHICAL_NAME_PROPERTY_KEY)) {
                bus.setProperty(UcteConverterConstants.GEOGRAPHICAL_NAME_PROPERTY_KEY, otherBus.getProperty(UcteConverterConstants.GEOGRAPHICAL_NAME_PROPERTY_KEY));
                break;
            }
        }
    }

    private static String getOrderCode(Branch<?> branch) {
        if (branch.hasProperty(UcteConverterConstants.ORDER_CODE)) {
            return branch.getProperty(UcteConverterConstants.ORDER_CODE);
        } else {
            return branch.getId().substring(branch.getId().length() - 1);
        }
    }

    private void moveLine(final Line line, final TwoSides side, final Bus bus) {
        final String newLineId = replaceSimpleBranchNode(line, side, bus.getId());
        final LineAdder adder = initializeLineAdderToMove(line, newLineId);
        setBranchAdderProperties(adder, line, side, bus);
        removeFromNetworkAndAliasesMap(line);
        final Line newLine = adder.add();
        copyCurrentLimits(line, newLine);
        copyProperties(line, newLine);
        LOGGER.debug("Line '{}' has been removed, new Line '{}' has been created", line.getId(), newLine.getId());
        addAliasesFromOldToNew(line, newLine);
    }

    private void moveTwoWindingsTransformer(final TwoWindingsTransformer transformer, final TwoSides side, final Bus bus) {
        final String newId = replaceSimpleBranchNode(transformer, side, bus.getId());
        final TwoWindingsTransformerAdder adder = initializeTwoWindingsTransformerAdderToMove(transformer, newId);
        setBranchAdderProperties(adder, transformer, side, bus);
        adder.setRatedS(transformer.getRatedS()); // FIXME : to remove when fixed in PowSyBl core next version
        TwoWindingsTransformer newTransformer = adder.add();
        copyCurrentLimits(transformer, newTransformer);
        copyProperties(transformer, newTransformer);
        copyTapChanger(transformer, newTransformer);
        removeFromNetworkAndAliasesMap(transformer);
        LOGGER.debug("TwoWindingsTransformer '{}' has been removed, new transformer '{}' has been created", transformer.getId(), newTransformer.getId());
        addAliasesFromOldToNew(transformer, newTransformer);
    }

    private void moveTieLine(TieLine tieLine, TwoSides side, Bus bus) {
        BoundaryLine boundaryLineToReplace = (side == TwoSides.ONE) ? tieLine.getBoundaryLine1() : tieLine.getBoundaryLine2();
        String newTieLineId = replaceTieLineNodeInTieLineId(tieLine, boundaryLineToReplace, bus.getId());
        TieLine newTieLine = replaceTieLine(tieLine, newTieLineId, boundaryLineToReplace, bus);
        copyCurrentLimits(tieLine, newTieLine);
        copyProperties(tieLine, newTieLine);
        LOGGER.debug("TieLine '{}' has been removed, new TieLine '{}' has been created", tieLine.getId(), newTieLine.getId());
        addAliasesFromOldToNew(tieLine, newTieLine);
    }

    private void addAliasesFromOldToNew(Identifiable<?> oldIdentifiable, Identifiable<?> newIdentifiable) {
        addAlias(newIdentifiable, oldIdentifiable.getId());
        oldIdentifiable.getAliases().forEach(alias -> addAlias(newIdentifiable, alias));
    }

    private void addAlias(Identifiable<?> identifiable, String alias) {
        identifiable.addAlias(alias);
        identifiableAliases.putIfAbsent(identifiable.getId(), new ArrayList<>());
        identifiableAliases.get(identifiable.getId()).add(alias);
    }

    private static void copyTapChanger(TwoWindingsTransformer transformerFrom, TwoWindingsTransformer transformerTo) {
        PhaseTapChanger pst = transformerFrom.getPhaseTapChanger();
        if (pst == null) {
            return;
        }
        PhaseTapChangerAdder ptca = transformerTo.newPhaseTapChanger()
            .setLowTapPosition(pst.getLowTapPosition())
            .setTapPosition(pst.getTapPosition())
            .setRegulationValue(pst.getRegulationValue())
            .setRegulationMode(pst.getRegulationMode());
        // NB: it is very important to sort the map when copying steps so as to keep the same positions
        pst.getAllSteps().entrySet()
            .stream().sorted(Map.Entry.comparingByKey())
            .map(Map.Entry::getValue).forEach(step ->
            ptca.beginStep()
                .setRho(step.getRho())
                .setAlpha(step.getAlpha())
                .setR(step.getR())
                .setX(step.getX())
                .setG(step.getG())
                .setB(step.getB())
                .endStep()
        );
        ptca.add();
    }

    private static void copyProperties(Identifiable<?> identifiableFrom, Identifiable<?> identifiableTo) {
        identifiableFrom.getPropertyNames().forEach(property ->
            identifiableTo.setProperty(property, identifiableFrom.getProperty(property))
        );
    }

    private LineAdder initializeLineAdderToMove(final Line line, final String newId) {
        return network.newLine(line)
                .setId(newId)
                .setName(newId)
                .setFictitious(line.isFictitious());
    }

    /**
     * Sets LineAdder's attributes identical to a given side of a branch
     * WARNING: This only works for bus breaker topology. UCTE import in PowSyBl is always done in bus breaker view.
     */
    private static BranchAdder<?, ?> setIdenticalToSide(Branch<?> branch, TwoSides side, BranchAdder<?, ?> adder) {
        if (side == TwoSides.ONE) {
            return adder.setVoltageLevel1(branch.getTerminal1().getVoltageLevel().getId())
                .setConnectableBus1(branch.getTerminal1().getBusBreakerView().getConnectableBus().getId())
                .setBus1(branch.getTerminal1().getBusBreakerView().getBus() != null ? branch.getTerminal1().getBusBreakerView().getBus().getId() : null);
        } else {
            return adder.setVoltageLevel2(branch.getTerminal2().getVoltageLevel().getId())
                .setConnectableBus2(branch.getTerminal2().getBusBreakerView().getConnectableBus().getId())
                .setBus2(branch.getTerminal2().getBusBreakerView().getBus() != null ? branch.getTerminal2().getBusBreakerView().getBus().getId() : null);
        }
    }

    private void setBranchAdderProperties(BranchAdder<?, ?> adder, Branch<?> branchToCopy, TwoSides sideToUpdate, Bus busToUpdate) {
        if (sideToUpdate == TwoSides.ONE) {
            setIdenticalToSide(branchToCopy, TwoSides.TWO, adder)
                .setConnectableBus1(busToUpdate.getId())
                .setBus1(busToUpdate.getId())
                .setVoltageLevel1(busToUpdate.getVoltageLevel().getId());
        } else if (sideToUpdate == TwoSides.TWO) {
            setIdenticalToSide(branchToCopy, TwoSides.ONE, adder)
                .setConnectableBus2(busToUpdate.getId())
                .setBus2(busToUpdate.getId())
                .setVoltageLevel2(busToUpdate.getVoltageLevel().getId());
        }
    }

    private String replaceSimpleBranchNode(Branch<?> branch, TwoSides side, String newNodeId) {
        String from = (side == TwoSides.ONE) ? newNodeId : branch.getTerminal1().getBusBreakerView().getConnectableBus().getId();
        String to = (side == TwoSides.ONE) ? branch.getTerminal2().getBusBreakerView().getConnectableBus().getId() : newNodeId;
        if (branch instanceof TwoWindingsTransformer) {
            // convention is inverted
            return generateUcteId(to, from, getOrderCode(branch));
        } else {
            return generateUcteId(from, to, getOrderCode(branch));
        }
    }

    private static String replaceTieLineNodeInTieLineId(TieLine tieLine, BoundaryLine boundaryLineToReplace, String newNodeId) {
        String nodeToReplace = getTieLineNodeToReplace(tieLine, boundaryLineToReplace);
        return tieLine.getId().replace(nodeToReplace, newNodeId);
    }

    private static BoundaryLine replaceBoundaryLineAtSide(TieLine tieLine, BoundaryLine boundaryLineToReplace, String newNodeId) {
        VoltageLevel voltageLevel = boundaryLineToReplace.getTerminal().getVoltageLevel();
        boundaryLineToReplace.remove();
        String nodeToReplace = getTieLineNodeToReplace(tieLine, boundaryLineToReplace);
        return voltageLevel.newBoundaryLine()
                .setId(boundaryLineToReplace.getId().replace(nodeToReplace, newNodeId))
                .setFictitious(boundaryLineToReplace.isFictitious())
                .setPairingKey(boundaryLineToReplace.getPairingKey())
                .setR(boundaryLineToReplace.getR())
                .setX(boundaryLineToReplace.getX())
                .setG(boundaryLineToReplace.getG())
                .setB(boundaryLineToReplace.getB())
                .setConnectableBus(newNodeId)
                .setBus(newNodeId)
                .setP0(boundaryLineToReplace.getP0())
                .setQ0(boundaryLineToReplace.getQ0())
                .add();
    }

    private static String getTieLineNodeToReplace(TieLine tieLine, BoundaryLine boundaryLineToReplace) {
        String node1 = boundaryLineToReplace.getId().substring(0, 8);
        String node2 = boundaryLineToReplace.getId().substring(9, 17);
        return node1.equals(tieLine.getPairingKey()) ? node2 : node1;
    }

    private TieLine replaceTieLine(TieLine tieLine, String newId, BoundaryLine boundaryLineToReplace, Bus bus) {
        BoundaryLine half1 = tieLine.getBoundaryLine1();
        BoundaryLine half2 = tieLine.getBoundaryLine2();
        removeFromNetworkAndAliasesMap(tieLine);
        BoundaryLine newHalf1 = (half1 == boundaryLineToReplace) ? replaceBoundaryLineAtSide(tieLine, boundaryLineToReplace, bus.getId()) : half1;
        BoundaryLine newHalf2 = (half2 == boundaryLineToReplace) ? replaceBoundaryLineAtSide(tieLine, boundaryLineToReplace, bus.getId()) : half2;
        return network.newTieLine()
            .setId(newId)
            .setBoundaryLine1(newHalf1.getId())
            .setBoundaryLine2(newHalf2.getId())
            .add();
    }

    private void removeFromNetworkAndAliasesMap(Connectable<?> connectable) {
        connectable.remove();
        identifiableAliases.remove(connectable.getId());
    }

    /**
     * TieLine do not implement Connectable interface anymore. But it still have a *remove* method
     */
    private void removeFromNetworkAndAliasesMap(TieLine tieLine) {
        tieLine.remove();
        identifiableAliases.remove(tieLine.getId());
    }

    private TwoWindingsTransformerAdder initializeTwoWindingsTransformerAdderToMove(final TwoWindingsTransformer twoWindingsTransformer, final String newId) {
        return twoWindingsTransformer.getSubstation()
                .orElseThrow(OpenRaoException::new)
                .newTwoWindingsTransformer(twoWindingsTransformer)
                .setEnsureIdUnicity(true)
                .setId(newId)
                .setR(twoWindingsTransformer.getR())
                .setFictitious(twoWindingsTransformer.isFictitious());
    }

    private static void copyCurrentLimits(Branch<?> branchFrom, Branch<?> branchTo) {
        branchFrom.getCurrentLimits1().ifPresent(currentLimits ->
                branchTo.getOrCreateSelectedOperationalLimitsGroup1()
                        .newCurrentLimits()
                        .setPermanentLimit(currentLimits.getPermanentLimit())
                        .add()
        );
        branchFrom.getCurrentLimits2().ifPresent(currentLimits ->
                branchTo.getOrCreateSelectedOperationalLimitsGroup2()
                        .newCurrentLimits()
                        .setPermanentLimit(currentLimits.getPermanentLimit())
                        .add()
        );
    }

    /**
     * Returns the connected branches to a given bus, and the side they're connected to it
     * If the branch has been moved, the move shall be taken into account
     */
    public Map<Branch<?>, TwoSides> getBranchesStillConnectedToBus(Bus bus) { // NOSONAR because network.getBranchStream() method returns Map<Branch, TwoSides> with no more type indication
        Map<Branch<?>, TwoSides> connectedBranches = new HashMap<>();
        network.getBranchStream()
            .forEach(branch -> {
                if (branch.getTerminal1().getBusBreakerView().getConnectableBus().equals(bus)) {
                    connectedBranches.put(branch, TwoSides.ONE);
                } else if (branch.getTerminal2().getBusBreakerView().getConnectableBus().equals(bus)) {
                    connectedBranches.put(branch, TwoSides.TWO);
                }
            });
        return connectedBranches;
    }

    /**
     * Objects moved by the modifier are not removed until they are no longer needed
     * Call this function when you want to remove these objects
     */
    public void commitAllChanges() {
        try {
            busesToRemove.forEach(this::effectivelyRemoveBus);
            busesToRemove = new HashSet<>();
            cleanAliases();
        } catch (PowsyblException e) {
            throw new OpenRaoException("Could not apply all changes to network", e);
        }
    }

    private void cleanAliases() {
        for (var identifiableAliasesEntry : identifiableAliases.entrySet()) {
            for (String alias : identifiableAliasesEntry.getValue()) {
                network.getIdentifiable(identifiableAliasesEntry.getKey()).removeAlias(alias);
            }
        }
    }
}
