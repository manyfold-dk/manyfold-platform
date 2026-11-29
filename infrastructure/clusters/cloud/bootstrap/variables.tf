# -----------------------------------------------------------------------------
# Inputs
#
# Every installation value is a required input without a default; gateway_ip
# defaults to null because its value exists only after the first apply.
# kube_apiserver_oidc has no default either, but accepts null: an installation
# without OIDC login sets it to null explicitly. The installation supplies the
# values in instance.auto.tfvars (loaded automatically) or in a -var-file; see
# README.md "Inputs". The variables of the redirect and brand DNS zones are
# declared in dns.tf, beside the only resources that use them.
# -----------------------------------------------------------------------------

# -----------------------------------------------------------------------------
# General
# -----------------------------------------------------------------------------

variable "cluster_name" {
  description = "Name of the Kubernetes cluster"
  type        = string
}

variable "environment" {
  description = "Environment name (e.g., production, staging)"
  type        = string
}

# -----------------------------------------------------------------------------
# Hetzner Cloud
# -----------------------------------------------------------------------------

variable "hcloud_location" {
  description = "Hetzner Cloud location (fsn1, nbg1, hel1)"
  type        = string
}

variable "hcloud_network_zone" {
  description = "Hetzner Cloud network zone of the node subnet; it must contain hcloud_location (e.g., eu-central)"
  type        = string
}

variable "controlplane_count" {
  description = "Number of control plane nodes"
  type        = number
}

variable "worker_count" {
  description = "Number of worker nodes"
  type        = number
}

variable "controlplane_node_type" {
  description = "Hetzner server type for control plane nodes"
  type        = string
}

variable "worker_node_type" {
  description = "Hetzner server type for worker nodes"
  type        = string
}

variable "api_load_balancer_type" {
  description = "Hetzner load balancer type for the Kubernetes API load balancer"
  type        = string
}

variable "talos_version" {
  description = "Talos Linux version"
  type        = string
}

variable "kubernetes_version" {
  description = "Kubernetes version"
  type        = string
}

# -----------------------------------------------------------------------------
# Network
# -----------------------------------------------------------------------------

variable "network_cidr" {
  description = "CIDR for the private network"
  type        = string
}

variable "subnet_cidr" {
  description = "CIDR for the node subnet"
  type        = string
}

variable "pod_cidr" {
  description = "CIDR for Kubernetes pods"
  type        = string
}

variable "service_cidr" {
  description = "CIDR for Kubernetes services"
  type        = string
}

# -----------------------------------------------------------------------------
# DNS (Cloudflare)
# -----------------------------------------------------------------------------

variable "cloudflare_zone_id" {
  description = "Cloudflare zone ID of the base domain (var.domain)"
  type        = string
  sensitive   = true
}

variable "cloudflare_account_id" {
  description = "Cloudflare Account ID for R2"
  type        = string
  sensitive   = true
}

variable "domain" {
  description = "Base domain for the cluster"
  type        = string
}

variable "api_subdomain" {
  description = "Subdomain for Kubernetes API endpoint"
  type        = string
}

variable "internal_subdomain" {
  description = "Subdomain under var.domain for internal-only hosts such as the registry mirrors (resolved on the nodes, not in public DNS)"
  type        = string
}

# -----------------------------------------------------------------------------
# Gateway / Registry Mirrors
# -----------------------------------------------------------------------------

variable "gateway_ip" {
  description = "Load balancer address the nodes use to reach the registry gateway (the Cilium Gateway, Hetzner CCM LoadBalancer), for internal registry mirror DNS; public or private depending on the installation's network. The address exists only after the cluster runs; leave it null on the first apply (see README.md \"Registry Mirrors\")"
  type        = string
  default     = null

  validation {
    condition     = var.gateway_ip == null || can(cidrhost("${var.gateway_ip}/32", 0))
    error_message = "gateway_ip must be null or an IP address."
  }
}

# -----------------------------------------------------------------------------
# Object storage (Cloudflare R2)
# -----------------------------------------------------------------------------

variable "velero_backups_bucket_name" {
  description = "R2 bucket for Velero backups (EU jurisdiction)"
  type        = string
}

variable "openbao_snapshots_bucket_name" {
  description = "R2 bucket for OpenBao Raft snapshots (EU jurisdiction)"
  type        = string
}

variable "velero_backups_replica_bucket_name" {
  description = "R2 bucket for the write-once replica of the Velero backups (EU jurisdiction)"
  type        = string
}

variable "tenant_carveouts_bucket_name" {
  description = "R2 bucket for tenant carve-out exports (EU jurisdiction)"
  type        = string
}

# -----------------------------------------------------------------------------
# Security / Lockdown
# -----------------------------------------------------------------------------

variable "lockdown_mode" {
  description = "Enable lockdown mode: restrict the firewall to admin IPs only and disable the public interface of the API load balancer"
  type        = bool
}

variable "lockdown_closes_api_load_balancer" {
  description = "In lockdown mode, also disable the public interface of the API load balancer. Switch it on only after every node carries the API host entry (README.md \"Lockdown Mode\"), because the nodes then reach the API over the private network only."
  type        = bool
}

variable "admin_ips" {
  description = "List of admin IP addresses allowed during lockdown (CIDR format, e.g., '<admin-address>/32')"
  type        = list(string)
}

# -----------------------------------------------------------------------------
# Kubernetes API access
# -----------------------------------------------------------------------------

variable "kube_apiserver_oidc" {
  description = "OIDC login for kube-apiserver: the issuer URL and the client ID that the ID tokens must carry; null for no OIDC login. Required: an installation without OIDC login sets null (README.md \"Kubernetes API Access\")"
  type = object({
    issuer_url = string
    client_id  = string
  })
  nullable = true

  validation {
    condition = var.kube_apiserver_oidc == null ? true : (
      startswith(var.kube_apiserver_oidc.issuer_url, "https://") &&
      length(trimspace(var.kube_apiserver_oidc.client_id)) > 0
    )
    error_message = "kube_apiserver_oidc must be null, or carry an https:// issuer_url and a non-empty client_id."
  }
}

variable "admin_kubeconfig_cert_lifetime" {
  description = "Lifetime of the client certificate in every admin kubeconfig that a control plane node's Talos API issues (talosctl kubeconfig, the talos_cluster_kubeconfig resource): Talos cluster.adminKubeconfig.certLifetime, a Go duration such as \"8h\" (README.md \"Kubernetes API Access\")"
  type        = string

  # timeadd parses the value with Go's duration parser, as Talos does. The
  # comparison rejects zero, negative and overflowing values: Talos would read a
  # zero lifetime as its one-year default.
  validation {
    condition = try(
      timecmp(timeadd("2000-01-01T00:00:00Z", var.admin_kubeconfig_cert_lifetime), "2000-01-01T00:01:00Z") >= 0,
      false
    )
    error_message = "admin_kubeconfig_cert_lifetime must be a Go duration of at least one minute, such as \"8h\" or \"90m\"."
  }
}
