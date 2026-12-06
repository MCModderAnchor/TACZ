package com.tacz.guns.resource.manager;

import com.google.gson.JsonParseException;
import com.tacz.guns.GunMod;
import com.tacz.guns.api.vmlib.LuaLibrary;
import net.minecraft.resources.FileToIdConverter;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.SimplePreparableReloadListener;
import net.minecraft.util.profiling.ProfilerFiller;
import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.jetbrains.annotations.NotNull;
import org.luaj.vm2.*;
import org.luaj.vm2.compiler.LuaC;
import org.luaj.vm2.lib.BaseLib;
import org.luaj.vm2.lib.Bit32Lib;
import org.luaj.vm2.lib.OneArgFunction;
import org.luaj.vm2.lib.TableLib;
import org.luaj.vm2.lib.jse.JseMathLib;
import org.luaj.vm2.lib.jse.JseStringLib;

import java.io.IOException;
import java.io.Reader;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

public class ScriptManager extends SimplePreparableReloadListener<Map<ResourceLocation, Supplier<LuaTable>>> {
    private static final Marker MARKER = MarkerManager.getMarker("ScriptLoader");
    private volatile Map<ResourceLocation, LuaTable> scriptMap = Map.of();
    private final FileToIdConverter fileToIdConverter;
    private final List<LuaLibrary> libraries;

    public ScriptManager(FileToIdConverter converter, List<LuaLibrary> libraries) {
        this.fileToIdConverter = converter;
        this.libraries = libraries;
    }

    @Override
    @NotNull
    protected Map<ResourceLocation, Supplier<LuaTable>> prepare(ResourceManager pResourceManager, ProfilerFiller pProfiler) {
        Map<ResourceLocation, Supplier<LuaTable>> scripts = new LinkedHashMap<>();
        Map<String, Supplier<LuaTable>> modules = new HashMap<>();
        Globals globals = createGlobals(modules);
        fileToIdConverter.listMatchingResources(pResourceManager).forEach((location, resource) -> {
            ResourceLocation id = fileToIdConverter.fileToId(location);
            String name = id.getNamespace() + "_" + id.getPath();
            Supplier<LuaTable> loader = moduleLoader(globals, name, resource);
            scripts.put(id, loader);
            // Distinct resource IDs can share the same legacy Lua import name.
            if (modules.putIfAbsent(name, loader) != null) {
                modules.put(name, () -> {
                    throw new LuaError("ambiguous gun pack module '" + name + "'");
                });
            }
        });
        return scripts;
    }

    @Override
    protected void apply(Map<ResourceLocation, Supplier<LuaTable>> scripts, ResourceManager pResourceManager, ProfilerFiller pProfiler) {
        Map<ResourceLocation, LuaTable> loaded = new HashMap<>();
        scripts.forEach((id, loader) -> {
            try {
                loaded.put(id, loader.get());
            } catch (LuaError error) {
                GunMod.LOGGER.warn(MARKER, "Failed to load script {}: {}", id, error.getMessage());
            }
        });
        scriptMap = Map.copyOf(loaded);
    }

    private static Supplier<LuaTable> moduleLoader(Globals globals, String name, Resource resource) {
        return new Supplier<>() {
            private LuaTable loaded;
            private boolean attempted;

            @Override
            public LuaTable get() {
                if (loaded != null) {
                    return loaded;
                }
                if (attempted) {
                    throw new LuaError("loop or previous error loading module '" + name + "'");
                }
                attempted = true;
                LuaTable result;
                try (Reader reader = resource.openAsReader()) {
                    result = globals.load(reader, name).call().checktable();
                } catch (IllegalArgumentException | IOException | JsonParseException error) {
                    throw new LuaError(error);
                }
                loaded = result;
                return loaded;
            }
        };
    }

    public LuaTable getScript(ResourceLocation id) {
        return scriptMap.get(id);
    }

    private static Globals secureStandardGlobals() {
        Globals globals = new Globals();
        globals.load(new BaseLib());
        globals.finder = filename -> null;
        globals.set("dofile", LuaValue.NIL);
        globals.set("loadfile", LuaValue.NIL);
        globals.set("load", LuaValue.NIL);
        globals.load(new Bit32Lib());
        globals.load(new TableLib());
        globals.load(new JseStringLib());
        // No CoroutineLib
        globals.load(new JseMathLib());
        // No JseIoLib
        // No JseOsLib
        // No LuajavaLib
        LoadState.install(globals);
        LuaC.install(globals);
        return globals;
    }

    private Globals createGlobals(Map<String, Supplier<LuaTable>> modules) {
        Globals globals = secureStandardGlobals();
        if (libraries != null) {
            libraries.forEach(library -> library.install(globals));
        }
        // Only resources collected for this reload may supply modules.
        globals.set("require", new OneArgFunction() {
            @Override
            public LuaValue call(LuaValue arg) {
                String name = arg.checkjstring();
                Supplier<LuaTable> loader = modules.get(name);
                if (loader == null) {
                    throw new LuaError("unregistered gun pack module '" + name + "'");
                }
                return loader.get();
            }
        });
        return globals;
    }
}
