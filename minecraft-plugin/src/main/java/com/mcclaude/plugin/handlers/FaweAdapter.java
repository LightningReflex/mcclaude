package com.mcclaude.plugin.handlers;

final class FaweAdapter implements WorldEditAdapter {
    @Override public boolean probe() { return WorldEditLinkage.probe(); }
}
