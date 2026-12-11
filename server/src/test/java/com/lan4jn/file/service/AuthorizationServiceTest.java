package com.lan4jn.file.service;

import com.lan4jn.file.dto.BucketPermissionDTO;
import com.lan4jn.file.dto.RolePermissionSaveRequest;
import com.lan4jn.file.entity.Permission;
import com.lan4jn.file.entity.Role;
import com.lan4jn.file.entity.RoleBucketPermission;
import com.lan4jn.file.entity.User;
import com.lan4jn.file.repository.PermissionRepository;
import com.lan4jn.file.repository.RoleRepository;
import com.lan4jn.file.repository.RoleBucketPermissionRepository;
import com.lan4jn.file.repository.UserRepository;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AuthorizationServiceTest {

    @Test
    void shouldResolveRolesByRoleCode() {
        UserRepository userRepository = mock(UserRepository.class);
        RoleRepository roleRepository = mock(RoleRepository.class);
        PermissionRepository permissionRepository = mock(PermissionRepository.class);
        RoleBucketPermissionRepository roleBucketPermissionRepository = mock(RoleBucketPermissionRepository.class);

        Role adminRole = new Role();
        adminRole.setCode("ADMIN");
        Role userRole = new Role();
        userRole.setCode("USER");

        when(roleRepository.findByCode("ADMIN")).thenReturn(Optional.of(adminRole));
        when(roleRepository.findByCode("USER")).thenReturn(Optional.of(userRole));

        AuthorizationService authorizationService = new AuthorizationService(
                userRepository, roleRepository, permissionRepository, roleBucketPermissionRepository);

        Set<Role> roles = authorizationService.resolveRoles(new String[]{"ADMIN", "USER"});

        assertEquals(Set.of(adminRole, userRole), roles);
    }

    @Test
    void shouldAssignPermissionsToRole() {
        UserRepository userRepository = mock(UserRepository.class);
        RoleRepository roleRepository = mock(RoleRepository.class);
        PermissionRepository permissionRepository = mock(PermissionRepository.class);
        RoleBucketPermissionRepository roleBucketPermissionRepository = mock(RoleBucketPermissionRepository.class);

        Role role = new Role();
        role.setId(1L);
        Permission permission = new Permission();
        permission.setId(10L);
        permission.setCode("file:download");

        when(roleRepository.findById(1L)).thenReturn(Optional.of(role));
        when(permissionRepository.findById(10L)).thenReturn(Optional.of(permission));
        when(roleRepository.save(any(Role.class))).thenAnswer(invocation -> invocation.getArgument(0));

        AuthorizationService authorizationService = new AuthorizationService(
                userRepository, roleRepository, permissionRepository, roleBucketPermissionRepository);

        Role saved = authorizationService.assignPermissionsToRole(1L, List.of(10L));

        assertEquals(Set.of(permission), saved.getPermissions());
    }

    @Test
    void hidesRetiredMinioPermissionsFromLegacyDatabaseWithoutHidingCustomPermissions() {
        PermissionRepository permissionRepository = mock(PermissionRepository.class);
        RoleRepository roleRepository = mock(RoleRepository.class);
        Permission oldMenu = permission("MENU_MINIO_KEYS", "MENU");
        Permission oldApi = permission("API_MINIO_KEY_MANAGE", "API");
        Permission newMenu = permission("MENU_DATASOURCES", "MENU");
        Permission custom = permission("API_CUSTOM_EXPORT", "API");
        Role role = new Role();
        role.setPermissions(Set.of(oldMenu, oldApi, newMenu, custom));
        when(permissionRepository.findAll()).thenReturn(List.of(oldMenu, oldApi, newMenu, custom));
        when(roleRepository.findById(1L)).thenReturn(Optional.of(role));
        AuthorizationService service = new AuthorizationService(mock(UserRepository.class), roleRepository,
                permissionRepository, mock(RoleBucketPermissionRepository.class));

        assertEquals(List.of(newMenu, custom), service.getPermissionTree());
        var detail = service.getRolePermissionDetail(1L);
        assertEquals(List.of("MENU_DATASOURCES"), detail.getMenuPermissions());
        assertEquals(List.of("API_CUSTOM_EXPORT"), detail.getApiPermissions());
    }

    private static Permission permission(String code, String type) {
        Permission permission = new Permission();
        permission.setCode(code);
        permission.setType(type);
        return permission;
    }

    @Test
    void shouldMergeDuplicateBucketPermissionEntries() {
        UserRepository userRepository = mock(UserRepository.class);
        RoleRepository roleRepository = mock(RoleRepository.class);
        PermissionRepository permissionRepository = mock(PermissionRepository.class);
        RoleBucketPermissionRepository roleBucketPermissionRepository = mock(RoleBucketPermissionRepository.class);

        Role role = new Role();
        role.setId(1L);
        role.setCode("USER");
        when(roleRepository.findById(1L)).thenReturn(Optional.of(role));
        when(roleRepository.save(any(Role.class))).thenAnswer(invocation -> invocation.getArgument(0));

        AuthorizationService authorizationService = new AuthorizationService(
                userRepository, roleRepository, permissionRepository, roleBucketPermissionRepository);

        BucketPermissionDTO item1 = new BucketPermissionDTO();
        item1.setBucketName("bucket-a");
        item1.setActions(List.of("READ"));
        BucketPermissionDTO item2 = new BucketPermissionDTO();
        item2.setBucketName("bucket-a");
        item2.setActions(List.of("UPLOAD"));

        RolePermissionSaveRequest request = new RolePermissionSaveRequest();
        request.setBucketPermissions(List.of(item1, item2));

        authorizationService.saveRolePermissions(1L, request);

        verify(roleBucketPermissionRepository, times(1)).deleteByRoleId(1L);
        verify(roleBucketPermissionRepository, times(1)).save(argThat((RoleBucketPermission relation) ->
                "bucket-a".equals(relation.getBucketName()) && "READ".equals(relation.getAction())
        ));
        verify(roleBucketPermissionRepository, times(1)).save(argThat((RoleBucketPermission relation) ->
                "bucket-a".equals(relation.getBucketName()) && "UPLOAD".equals(relation.getAction())
        ));
    }
}
