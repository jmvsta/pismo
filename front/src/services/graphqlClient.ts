import { API_BASE_URL } from '../config/env.ts'

const AUTH_TOKEN_STORAGE_KEY = 'pismo_auth_token'

export interface GraphqlError {
  message: string
  extensions?: { classification?: string }
}

export class GraphqlRequestError extends Error {
  readonly errors: GraphqlError[]

  constructor(errors: GraphqlError[]) {
    super(errors.map((error) => error.message).join('; '))
    this.errors = errors
  }
}

export class NetworkError extends Error {
  constructor() {
    super('Could not reach the server. Check your connection and try again.')
  }
}

export class ServerUnavailableError extends Error {
  readonly status: number

  constructor(status: number) {
    super('The server is temporarily unavailable. Please try again in a moment.')
    this.status = status
  }
}

interface GraphqlResponseBody<TData> {
  data?: TData
  errors?: GraphqlError[]
}

type UnauthorizedListener = () => void

let unauthorizedListeners: UnauthorizedListener[] = []

// Lets stores react (e.g. clear the current user) the instant any request comes back
// unauthorized, instead of only the one page that happened to make that request.
export function onUnauthorized(listener: UnauthorizedListener): () => void {
  unauthorizedListeners.push(listener)
  return () => {
    unauthorizedListeners = unauthorizedListeners.filter((registered) => registered !== listener)
  }
}

export class GraphqlClient {
  private readonly endpoint: string
  private authToken: string | null

  constructor(endpoint: string = `${API_BASE_URL}/graphql`) {
    this.endpoint = endpoint
    this.authToken = localStorage.getItem(AUTH_TOKEN_STORAGE_KEY)
  }

  setAuthToken(token: string | null): void {
    this.authToken = token
    if (token) {
      localStorage.setItem(AUTH_TOKEN_STORAGE_KEY, token)
    } else {
      localStorage.removeItem(AUTH_TOKEN_STORAGE_KEY)
    }
  }

  getAuthToken(): string | null {
    return this.authToken
  }

  async request<TData, TVariables extends Record<string, unknown> = Record<string, never>>(
    query: string,
    variables?: TVariables,
  ): Promise<TData> {
    const headers: Record<string, string> = { 'Content-Type': 'application/json' }
    if (this.authToken) {
      headers.Authorization = `Bearer ${this.authToken}`
    }

    let response: Response
    try {
      response = await fetch(this.endpoint, {
        method: 'POST',
        headers,
        body: JSON.stringify({ query, variables }),
      })
    } catch {
      throw new NetworkError()
    }

    if (!response.ok) {
      if (response.status === 413) throw new Error('This file is too large to upload. Please choose a smaller photo.')
      if (response.status >= 500) throw new ServerUnavailableError(response.status)
      throw new Error(`GraphQL request failed with status ${response.status}`)
    }

    const body = (await response.json()) as GraphqlResponseBody<TData>

    if (body.errors?.length) {
      if (body.errors.some((error) => error.extensions?.classification === 'UNAUTHORIZED')) {
        this.setAuthToken(null)
        unauthorizedListeners.forEach((listener) => listener())
      }
      throw new GraphqlRequestError(body.errors)
    }

    return body.data as TData
  }
}

export const graphqlClient = new GraphqlClient()
