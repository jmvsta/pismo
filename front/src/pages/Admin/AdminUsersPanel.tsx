import { useEffect, useState } from 'react'
import { userService } from '../../services/user/index.ts'
import type { User, UserRole, UserStatus } from '../../services/user/index.ts'
import { useUserStore } from '../../store/userStore.ts'

const ROLES: UserRole[] = ['USER', 'MODERATOR', 'ADMIN']

type PanelStatus = 'idle' | 'loading' | 'ready' | 'error'

function AdminUsersPanel() {
  const currentUser = useUserStore((state) => state.currentUser)
  const loadCurrentUser = useUserStore((state) => state.loadCurrentUser)
  const isAdmin = currentUser?.role === 'ADMIN'
  const [users, setUsers] = useState<User[]>([])
  const [status, setStatus] = useState<PanelStatus>('idle')
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    let cancelled = false

    function load() {
      setStatus('loading')
      userService
        .users()
        .then((data) => {
          if (cancelled) return
          setUsers(data)
          setStatus('ready')
        })
        .catch((err) => {
          if (cancelled) return
          setError(err instanceof Error ? err.message : 'Failed to load users.')
          setStatus('error')
        })
    }

    load()
    return () => {
      cancelled = true
    }
  }, [])

  const handleRoleChange = async (userId: string, role: UserRole) => {
    setError(null)
    try {
      if (userId === currentUser?.id && role !== 'ADMIN') {
        if (!window.confirm(`Change your own role to ${role}? You will lose admin access.`)) return
      }
      const updated = await userService.setUserRole(userId, role)
      setUsers((current) => current.map((user) => (user.id === updated.id ? updated : user)))
      if (updated.id === currentUser?.id) await loadCurrentUser()
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Failed to update the role.')
    }
  }

  const applyStatus = async (userId: string, status: UserStatus) => {
    setError(null)
    try {
      const updated = await userService.setUserStatus(userId, status)
      setUsers((current) => current.map((u) => (u.id === updated.id ? updated : u)))
      if (updated.id === currentUser?.id) await loadCurrentUser()
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Failed to update the status.')
    }
  }

  const handleToggleStatus = (user: User) => {
    if (user.id === currentUser?.id && user.status !== 'SUSPENDED') {
      if (!window.confirm('Ban your own account? You will be signed out of moderation.')) return
    }
    applyStatus(user.id, user.status === 'SUSPENDED' ? 'ACTIVE' : 'SUSPENDED')
  }

  const handleDelete = (user: User) => {
    if (!window.confirm(`Permanently delete ${user.nickname}'s account? This can be reversed with "Restore".`)) return
    applyStatus(user.id, 'DELETED')
  }

  const handleRestore = (user: User) => {
    applyStatus(user.id, 'ACTIVE')
  }

  if (status === 'idle' || status === 'loading') {
    return <p className="text-muted admin-empty">Loading users…</p>
  }

  if (status === 'error') {
    return <p className="text-muted admin-empty">{error}</p>
  }

  return (
    <div>
      {error && <p className="text-muted admin-empty">{error}</p>}
      <div className="table-scroll">
        <table className="table">
          <thead>
            <tr>
              <th>Nickname</th>
              <th>Email</th>
              <th>Role</th>
              <th>Status</th>
              <th></th>
            </tr>
          </thead>
          <tbody>
            {users.map((user) => {
              const isSelf = user.id === currentUser?.id
              const canManageStatus = isAdmin || user.role === 'USER'
              return (
                <tr key={user.id}>
                  <td>
                    {user.nickname}
                    {isSelf && <span className="text-muted"> (you)</span>}
                  </td>
                  <td className="text-muted">{user.email}</td>
                  <td>
                    {isAdmin ? (
                      <select
                        className="input"
                        value={user.role}
                        onChange={(e) => handleRoleChange(user.id, e.target.value as UserRole)}
                      >
                        {ROLES.map((role) => (
                          <option key={role} value={role}>
                            {role}
                          </option>
                        ))}
                      </select>
                    ) : (
                      // Moderators can't change roles -- read-only.
                      <span>{user.role}</span>
                    )}
                  </td>
                  <td>
                    <span className={user.status === 'ACTIVE' ? 'tag tag-accent' : 'tag tag-neutral'}>
                      {user.status}
                    </span>
                  </td>
                  <td>
                    {canManageStatus &&
                      (user.status === 'DELETED' ? (
                        <button type="button" className="btn btn-secondary" onClick={() => handleRestore(user)}>
                          Restore
                        </button>
                      ) : (
                        <span className="flex gap-2">
                          <button
                            type="button"
                            className="btn btn-secondary"
                            onClick={() => handleToggleStatus(user)}
                          >
                            {user.status === 'SUSPENDED' ? 'Unban' : 'Ban'}
                          </button>
                          <button type="button" className="btn btn-secondary" onClick={() => handleDelete(user)}>
                            Delete
                          </button>
                        </span>
                      ))}
                  </td>
                </tr>
              )
            })}
          </tbody>
        </table>
      </div>
    </div>
  )
}

export default AdminUsersPanel
