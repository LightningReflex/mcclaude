package com.mcclaude.plugin.worldedit;

import javax.management.InstanceAlreadyExistsException;
import javax.management.JMException;
import javax.management.ObjectName;
import javax.management.modelmbean.DescriptorSupport;
import javax.management.modelmbean.ModelMBeanInfoSupport;
import javax.management.modelmbean.RequiredModelMBean;
import java.lang.management.ManagementFactory;
import java.util.UUID;

/** The JVM platform registry outlives every Bukkit plugin instance and classloader. */
final class WorldEditProcessInterlock {
    private static final String DOMAIN = "com.mcclaude.worldedit";
    private static final String TYPE = "SessionReservation";
    private static final String TOKEN = "mcclaudeReservationToken";

    record Reservation(ObjectName name, String token) {
        void release() {
            try {
                var server = ManagementFactory.getPlatformMBeanServer();
                synchronized (server) {
                    if (server.isRegistered(name)
                            && token.equals(server.getMBeanInfo(name).getDescriptor().getFieldValue(TOKEN))) {
                        server.unregisterMBean(name);
                    }
                }
            } catch (JMException | RuntimeException e) {
                // A failed release must leave the process interlocked.
            }
        }
    }

    static Reservation acquire(UUID world) {
        try {
            var name = new ObjectName(DOMAIN + ":type=" + TYPE + ",world=" + world);
            var pattern = new ObjectName(DOMAIN + ":type=" + TYPE + ",*");
            var server = ManagementFactory.getPlatformMBeanServer();
            synchronized (server) {
                if (server.isRegistered(name)
                        || server.queryNames(pattern, null).size() >= WorldEditOperationRegistry.CAPACITY) return null;
                String token = UUID.randomUUID().toString();
                String beanClass = RequiredModelMBean.class.getName();
                var descriptor = new DescriptorSupport("name=" + beanClass, "descriptorType=mbean", TOKEN + "=" + token);
                var info = new ModelMBeanInfoSupport(beanClass, "McClaude WorldEdit session reservation",
                        null, null, null, null, descriptor);
                // Only a JDK object is retained. An uncertain reservation pins no plugin classloader.
                server.registerMBean(new RequiredModelMBean(info), name);
                return new Reservation(name, token);
            }
        } catch (InstanceAlreadyExistsException e) {
            return null;
        } catch (JMException | RuntimeException | LinkageError e) {
            throw new IllegalStateException("WorldEdit process interlock is unavailable", e);
        }
    }

    private WorldEditProcessInterlock() {}
}
