/* OwlPlug
 * Copyright (C) 2021 Arthur <dropsnorz@gmail.com>
 *
 * This file is part of OwlPlug.
 *
 * OwlPlug is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License version 3
 * as published by the Free Software Foundation.
 *
 * OwlPlug is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with OwlPlug.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.owlplug.project.tasks;

import com.owlplug.core.tasks.AbstractTask;
import com.owlplug.core.tasks.TaskResult;
import com.owlplug.core.utils.FileUtils;
import com.owlplug.project.model.DawProject;
import com.owlplug.project.model.ProjectFootprint;
import com.owlplug.project.repositories.DawProjectRepository;
import com.owlplug.project.repositories.ProjectFootprintRepository;
import com.owlplug.project.tasks.discovery.ProjectExplorer;
import com.owlplug.project.tasks.discovery.ProjectExplorerException;
import com.owlplug.project.tasks.discovery.ableton.AbletonProjectExplorer;
import com.owlplug.project.tasks.discovery.dawproject.DawprojectProjectExplorer;
import com.owlplug.project.tasks.discovery.reaper.ReaperProjectExplorer;
import com.owlplug.project.tasks.discovery.studioone.StudioOneProjectExplorer;
import com.owlplug.recipe.repositories.RecipeRepository;
import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.StreamSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ProjectSyncTask extends AbstractTask {

  private final Logger log = LoggerFactory.getLogger(this.getClass());

  private boolean hasParseErrors = false;
  private final DawProjectRepository projectRepository;
  private final RecipeRepository recipeRepository;
  private final ProjectFootprintRepository projectFootprintRepository;
  private final List<String> projectDirectories;
  private final boolean collectBackupFiles;

  public ProjectSyncTask(DawProjectRepository projectRepository,
                         RecipeRepository recipeRepository,
                         ProjectFootprintRepository projectFootprintRepository,
                         List<String> projectDirectories,
                         boolean collectBackupFiles) {
    this.projectRepository = projectRepository;
    this.projectFootprintRepository = projectFootprintRepository;
    this.recipeRepository = recipeRepository;
    this.projectDirectories = projectDirectories;
    this.collectBackupFiles = collectBackupFiles;
    setName("Sync DAW projects");
  }


  @Override
  protected TaskResult start() throws Exception {

    log.debug("Starting project sync task");
    this.updateProgress(0,1);

    Map<String, DawProject> existingProjects = StreamSupport.stream(projectRepository.findAll().spliterator(), false)
            .filter(project -> project.getPath() != null)
            .collect(HashMap::new, (map, project) -> map.put(project.getPath(), project), HashMap::putAll);
    Set<String> synchronizedProjectPaths = new HashSet<>();

    // Collect files from all project directories
    List<File> baseFiles = new ArrayList<>();
    for (String directory : projectDirectories) {
      File dir = new File(directory);
      this.updateMessage("Syncing projects from: " + dir.getAbsolutePath());
      if (dir.isDirectory()) {
        baseFiles.addAll(FileUtils.listUniqueFilesAndDirs(dir));
      }
    }

    // Filter collected files
    List<File> filteredFiles = baseFiles.stream()
                                   // Filter out HFS metadata files starting with "._"
                                   .filter(file -> !file.getName().startsWith("._"))
                                   .toList();

    this.setMaxProgress(filteredFiles.size());

    List<ProjectExplorer> explorers = List.of(
        new AbletonProjectExplorer(),
        new ReaperProjectExplorer(),
        new StudioOneProjectExplorer(),
        new DawprojectProjectExplorer()
    );

    for (File file : filteredFiles) {
      this.commitProgress(1);
      for (ProjectExplorer explorer : explorers) {
        if (explorer.canExploreFile(file)) {
          boolean isBackup = explorer.isBackupFile(file);
          if (isBackup && !collectBackupFiles) {
            log.debug("Skipping backup file (backup collection disabled): {}", file.getAbsolutePath());
            break;
          }
          try {
            this.updateMessage("Analyzing project file: " + file.getAbsolutePath());
            DawProject project = explorer.explore(file);
            if (project != null) {
              project.setBackup(isBackup);
              ProjectFootprint footprint = projectFootprintRepository.findByPath(project.getPath());
              if (footprint == null) {
                footprint = projectFootprintRepository.saveAndFlush(new ProjectFootprint(project.getPath()));
              }
              project.setFootprint(footprint);
              upsertProject(project, existingProjects);
              synchronizedProjectPaths.add(project.getPath());
            }
          } catch (ProjectExplorerException e) {
            hasParseErrors = true;
            log.error("Failed to parse project file, skipping: {}", file.getAbsolutePath(), e);
          }
          break;
        }
      }
    }

    removeDeletedProjects(existingProjects, synchronizedProjectPaths);

    if (hasParseErrors) {
      this.updateMessage("Projects synchronized. Some files cannot be parsed, check application logs in Settings.");
    } else {
      this.updateMessage("All projects are synchronized");
    }
    this.updateProgress(1,1);

    return completed();
  }

  private void upsertProject(DawProject project, Map<String, DawProject> existingProjects) {
    DawProject existingProject = existingProjects.get(project.getPath());
    if (existingProject == null) {
      projectRepository.save(project);
      return;
    }

    existingProject.setFootprint(project.getFootprint());
    existingProject.setApplication(project.getApplication());
    existingProject.setAppFullName(project.getAppFullName());
    existingProject.setCreatedAt(project.getCreatedAt());
    existingProject.setFormatVersion(project.getFormatVersion());
    existingProject.setLastModifiedAt(project.getLastModifiedAt());
    existingProject.setName(project.getName());
    existingProject.setBackup(project.isBackup());

    existingProject.getPlugins().clear();
    project.getPlugins().forEach(plugin -> {
      plugin.setProject(existingProject);
      existingProject.getPlugins().add(plugin);
    });
    projectRepository.save(existingProject);
  }

  private void removeDeletedProjects(Map<String, DawProject> existingProjects, Set<String> synchronizedProjectPaths) {
    existingProjects.values().stream()
            .filter(project -> !synchronizedProjectPaths.contains(project.getPath()))
            .forEach(project -> {
              recipeRepository.deleteProjectLinks(project.getId());
              projectRepository.delete(project);
            });
  }
}
