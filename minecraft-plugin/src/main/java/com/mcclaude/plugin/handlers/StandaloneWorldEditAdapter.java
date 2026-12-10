package com.mcclaude.plugin.handlers;

final class StandaloneWorldEditAdapter implements WorldEditAdapter {
    @Override public boolean probe() { return WorldEditLinkage.probe(); }
}
