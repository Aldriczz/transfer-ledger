variable "name" {
  description = "Start of the name of everything"
  type        = string
  default     = "transfer-ledger"
}

variable "region" {
  type    = string
  default = "ap-southeast-3" # Jakarta
}

variable "network" {
  description = "Addresses of the private network"
  type        = string
  default     = "10.20.0.0/16"
}

variable "kubernetes_version" {
  type    = string
  default = "1.36"
}

variable "administrator_addresses" {
  description = "Networks from which kubectl may reach the cluster, for example [\"203.0.113.7/32\"]"
  type        = list(string)
  validation {
    condition     = length(var.administrator_addresses) > 0 && !contains(var.administrator_addresses, "0.0.0.0/0")
    error_message = "Name the networks of the administrators. The whole internet is not one of them."
  }
}

variable "administrators" {
  description = "ARNs of the IAM roles that may do everything in the cluster"
  type        = list(string)
}

variable "node_type" {
  type    = string
  default = "t3.large"
}

variable "database_type" {
  type    = string
  default = "db.t4g.medium"
}

variable "redis_type" {
  type    = string
  default = "cache.t4g.small"
}

# Ephemeral: Terraform hands it to AWS and writes it neither into the plan nor into the state.
variable "redis_password" {
  type      = string
  sensitive = true
  ephemeral = true
  validation {
    condition     = length(var.redis_password) >= 32
    error_message = "Use at least 32 characters, for example from: openssl rand -hex 32"
  }
}

variable "redis_password_version" {
  description = "Add one to send a new redis_password"
  type        = number
  default     = 1
}
